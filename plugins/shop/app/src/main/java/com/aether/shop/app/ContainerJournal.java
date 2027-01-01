package com.aether.shop.app;

import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.player.ItemTransferLedger.State;
import com.aether.shop.api.ShopEscrow;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopEscrow.Entry;
import com.aether.shop.api.ShopEscrow.Order;
import com.aether.shop.api.ShopStorage;
import com.aether.shop.api.ShopStorage.Offer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 物理库存的未知结果必须由管理员按原操作号一次裁决。仅明确拒绝的结算才能申请新的尝试号。 */
record ContainerJournal(ShopJournal store, ShopEscrow escrow,
                        BiConsumer<UUID, UUID> onPurchase) implements ShopStorage.Exchange {
    private static final Logger LOG = LoggerFactory.getLogger(ContainerJournal.class);

    enum TradeState {
        FUNDING, TAKING, INSERTING, PAYOUT, REFUND, CANCEL,
        BLOCKED_PAYOUT, BLOCKED_REFUND, BLOCKED_CANCEL,
        FROZEN_TAKE, FROZEN_INSERT, SETTLED, ROLLED_BACK;

        TradeState blocked() {
            return switch (this) {
                case PAYOUT -> BLOCKED_PAYOUT;
                case REFUND -> BLOCKED_REFUND;
                case CANCEL -> BLOCKED_CANCEL;
                default -> throw new IllegalStateException("Cannot block state " + this);
            };
        }

        @Nullable TradeState unblocked() {
            return switch (this) {
                case BLOCKED_PAYOUT -> PAYOUT;
                case BLOCKED_REFUND -> REFUND;
                case BLOCKED_CANCEL -> CANCEL;
                default -> null;
            };
        }
    }

    record Payment(UUID id, UUID customer, UUID owner, boolean buying, CurrencyId coin, long amount, long tax) {
        UUID payer() { return buying ? customer : owner; }
        UUID seller() { return buying ? owner : customer; }

        Entry fundEntry() {
            return new Entry.Fund(id, new Order(Account.CONTAINER, id, 0, coin), payer(), amount);
        }

        Entry releaseEntry(boolean payout, UUID op) {
            var order = new Order(Account.CONTAINER, id, 1, coin);
            return payout ? new Entry.Fill(op, order, seller(), amount, tax)
                    : new Entry.Cancel(op, order, payer(), amount);
        }
    }

    record Deal(Payment money, UUID box, String goods, @Nullable UUID ticket, UUID payout, UUID refund, TradeState state) {}

    private static final String SELECT = """
            SELECT op,box,player,owner,buy,coin,gross,goods,ticket,payout,refund,state,tax FROM shop_box_trades
            """;

    static List<String> ddl() {
        return List.of("""
                CREATE TABLE shop_box_trades(
                  op TEXT PRIMARY KEY, box TEXT NOT NULL, player TEXT NOT NULL, owner TEXT NOT NULL,
                  buy INTEGER NOT NULL, coin TEXT NOT NULL, gross INTEGER NOT NULL, goods TEXT NOT NULL,
                  ticket TEXT UNIQUE, payout TEXT NOT NULL UNIQUE, refund TEXT NOT NULL UNIQUE,
                  state TEXT NOT NULL, delivery TEXT UNIQUE, version INTEGER NOT NULL,
                  tax INTEGER NOT NULL DEFAULT 0)
                """, """
                CREATE TABLE shop_box_changes(
                  op TEXT NOT NULL, world TEXT NOT NULL, part INTEGER NOT NULL, slot INTEGER NOT NULL,
                  before_count INTEGER NOT NULL, after_count INTEGER NOT NULL, PRIMARY KEY(op, part, slot))
                """,
                "CREATE TABLE shop_box_attempts(op TEXT NOT NULL, prior TEXT PRIMARY KEY, attempt TEXT UNIQUE NOT NULL, actor TEXT NOT NULL)",
                "CREATE INDEX container_states ON shop_box_trades(state)",
                "CREATE INDEX shop_box_history ON shop_box_trades(box, owner, state)",
                "CREATE TABLE shop_box_checks(ticket TEXT PRIMARY KEY, box TEXT NOT NULL, op TEXT NOT NULL)",
                "CREATE INDEX unresolved_slots ON shop_box_checks(box)",
                "CREATE TABLE shop_box_reviews(op TEXT PRIMARY KEY, reviewer TEXT NOT NULL, verdict TEXT NOT NULL)");
    }

    @Override public CompletableFuture<Boolean> trade(Offer offer, Supplier<CompletableFuture<Boolean>> take,
                                                       Supplier<CompletableFuture<Boolean>> deposit) {
        return begin(offer).thenCompose(d -> escrow.post(d.money().fundEntry()).thenCompose(payment -> {
            if (!payment.committed()) return finish(d, TradeState.FUNDING);
            return arm(d).thenCompose(armed -> withdraw(armed, take, deposit));
        }));
    }

    private CompletableFuture<Boolean> withdraw(Deal d, Supplier<CompletableFuture<Boolean>> take,
                                                 Supplier<CompletableFuture<Boolean>> deposit) {
        var task = completedFuture(d).thenCompose(ignored -> take.get()).thenCompose(ok -> taken(d, ok));
        return store.items().guard(Objects.requireNonNull(d.ticket()), task).thenCompose(state -> {
            if (state != TradeState.INSERTING) return release(d, state);
            return deposit.get().thenCompose(ok -> {
                var next = ok ? TradeState.PAYOUT : TradeState.REFUND;
                return phase(d, TradeState.INSERTING, next).thenCompose(v -> release(d, next));
            });
        }).exceptionallyCompose(error -> freeze(d).thenCompose(v -> CompletableFuture.failedFuture(error)));
    }

    private CompletableFuture<Void> freeze(Deal d) {
        return store.pool().writeVoidAsync(s -> s.update("""
                UPDATE shop_box_trades SET state=CASE state WHEN 'TAKING' THEN 'FROZEN_TAKE' ELSE 'FROZEN_INSERT' END
                WHERE op=? AND state IN ('TAKING','INSERTING')
                """, p -> p.setString(1, d.money().id().toString())));
    }

    private static void check(int count) {
        if (count != 1) throw new IllegalStateException("Concurrent container change");
    }

    private CompletableFuture<Deal> begin(Offer box) {
        return store.pool().writeAsync(s -> {
            var m = s.queryOne("SELECT owner,coin,buy,sell FROM shop_boxes WHERE id=? AND version=? AND state='ACTIVE' AND paused=0",
                    p -> p.setString(1, box.box().toString()).setLong(2, box.version()), r -> {
                        long gross = Math.multiplyExact(r.getLong(box.buying() ? 3 : 4), box.quantity());
                        long tax = MoneyMath128.multiplyPpm(gross, box.taxPpm(), MoneyMath128.Rounding.FLOOR);
                        return new Payment(box.operation(), box.player(), UUID.fromString(r.getString(1)), box.buying(),
                                CurrencyId.of(r.getString(2)), gross, tax);
                    });
            if (m == null || m.amount() <= 0 || m.owner().equals(m.customer())) throw new IllegalStateException("Invalid shop");
            check(s.update("UPDATE shop_boxes SET state='TRADING' WHERE id=? AND version=? AND state='ACTIVE'",
                    p -> p.setString(1, box.box().toString()).setLong(2, box.version())));
            String goods = box.goods();
            var d = new Deal(m, box.box(), goods, null, UUID.randomUUID(), UUID.randomUUID(), TradeState.FUNDING);
            s.update("""
                    INSERT INTO shop_box_trades(op,box,player,owner,buy,coin,gross,goods,ticket,payout,refund,state,delivery,version,tax)
                    VALUES(?,?,?,?,?,?,?,?,NULL,?,?,'FUNDING',NULL,?,?)
                    """, p -> p.setString(1, m.id().toString()).setString(2, box.box().toString())
                    .setString(3, m.customer().toString()).setString(4, m.owner().toString())
                    .setInt(5, m.buying() ? 1 : 0).setString(6, m.coin().code()).setLong(7, m.amount())
                    .setString(8, goods).setString(9, d.payout().toString()).setString(10, d.refund().toString())
                    .setLong(11, box.version()).setLong(12, m.tax()));
            for (var slot : box.stock().slots()) {
                s.update("INSERT INTO shop_box_changes(op,world,part,slot,before_count,after_count) VALUES(?,?,?,?,?,?)",
                        p -> p.setString(1, m.id().toString()).setString(2, box.world().toString())
                                .setLong(3, slot.index() < 27 ? box.first() : box.second()).setInt(4, slot.index() % 27)
                                .setInt(5, slot.before()).setInt(6, slot.after()));
            }
            return d;
        });
    }

    // 入金确认前没有实物操作。只有取得 TAKING 凭据后，区域回调才有资格扣取。
    private CompletableFuture<Deal> arm(Deal d) {
        return store.pool().writeAsync(s -> {
            var m = d.money();
            UUID ticket = store.items().reserve(s, m.seller(), m.id().toString(), "container", d.goods());
            check(s.update("UPDATE shop_box_trades SET state='TAKING',ticket=? WHERE op=? AND state='FUNDING'",
                    p -> p.setString(1, ticket.toString()).setString(2, m.id().toString())));
            return new Deal(m, d.box(), d.goods(), ticket, d.payout(), d.refund(), TradeState.TAKING);
        });
    }

    private CompletableFuture<TradeState> taken(Deal d, boolean ok) {
        return store.pool().writeAsync(s -> {
            var m = d.money();
            var ticket = Objects.requireNonNull(d.ticket());
            if (ok) store.items().consumeWithdrawal(s, ticket, m.seller(), m.id().toString(), "container", d.goods());
            else if (!store.items().transition(s, ticket, State.TAKING, State.VOID, "container")) throw new IllegalStateException();
            var next = !ok ? TradeState.CANCEL : m.buying() ? TradeState.PAYOUT : TradeState.INSERTING;
            advance(s, d, TradeState.TAKING, next);
            return next;
        });
    }

    private CompletableFuture<Void> phase(Deal d, TradeState from, TradeState to) {
        return store.pool().writeVoidAsync(s -> advance(s, d, from, to));
    }

    private static void advance(SqlSession s, Deal d, TradeState from, TradeState to) {
        check(s.update("UPDATE shop_box_trades SET state=? WHERE op=? AND state=?",
                p -> p.setString(1, to.name()).setString(2, d.money().id().toString()).setString(3, from.name())));
        if (to == TradeState.PAYOUT) {
            check(s.update("UPDATE shop_boxes SET stamp=? WHERE id=? AND state='TRADING'",
                    p -> p.setString(1, d.money().id().toString()).setString(2, d.box().toString())));
        }
    }

    private CompletableFuture<Boolean> release(Deal d, TradeState state) {
        boolean deliver = state == TradeState.PAYOUT;
        var entry = d.money().releaseEntry(deliver, deliver ? d.payout() : d.refund());
        return escrow.post(entry).thenCompose(result -> {
            if (result.committed()) return finish(d, state);
            return phase(d, state, state.blocked()).thenCompose(v ->
                    CompletableFuture.failedFuture(new IllegalStateException("Escrow payment refused " + d.money().id())));
        });
    }

    private static void unlock(SqlSession s, Deal d) {
        check(s.update("UPDATE shop_boxes SET state='ACTIVE' WHERE id=? AND state='TRADING'",
                p -> p.setString(1, d.box().toString())));
    }

    private CompletableFuture<Boolean> finish(Deal d, TradeState from) {
        boolean paid = from == TradeState.PAYOUT;
        return store.pool().writeAsync(s -> {
            unlock(s, d);
            Payment m = d.money();
            UUID ticket = null;
            if (from == TradeState.REFUND || paid && m.buying()) {
                ticket = store.items().issueReady(s, paid ? m.customer() : m.seller(), m.id().toString(), "container", d.goods());
            }
            var delivery = ticket == null ? null : ticket.toString();
            check(s.update("UPDATE shop_box_trades SET state=?,delivery=? WHERE op=? AND state=?",
                    p -> p.setString(1, (paid ? TradeState.SETTLED : TradeState.ROLLED_BACK).name())
                            .setString(2, delivery).setString(3, m.id().toString()).setString(4, from.name())));
            return ticket;
        }).thenApply(ticket -> {
            if (paid && ticket != null) onPurchase.accept(d.money().customer(), ticket);
            return paid;
        });
    }

    private static Deal read(SqlRow r) {
        return new Deal(new Payment(UUID.fromString(r.getString(1)), UUID.fromString(r.getString(3)),
                UUID.fromString(r.getString(4)), r.getInt(5) == 1, CurrencyId.of(r.getString(6)), r.getLong(7), r.getLong(13)),
                UUID.fromString(r.getString(2)), r.getString(8), r.nullableString(9) == null ? null : UUID.fromString(r.getString(9)),
                UUID.fromString(r.getString(10)), UUID.fromString(r.getString(11)), TradeState.valueOf(r.getString(12)));
    }

    static @Nullable UUID reviewedTake(SqlSession s, UUID ticket, String actor, boolean returned) {
        var d = s.queryOne(SELECT + " WHERE ticket=? AND state IN ('FROZEN_TAKE','TAKING')",
                p -> p.setString(1, ticket.toString()), ContainerJournal::read);
        if (d == null) {
            var box = s.queryOne("SELECT box FROM shop_box_checks WHERE ticket=?",
                    p -> p.setString(1, ticket.toString()), r -> r.getString(1));
            if (box != null) {
                check(s.update("DELETE FROM shop_box_checks WHERE ticket=?", p -> p.setString(1, ticket.toString())));
                s.update("""
                        UPDATE shop_boxes SET state='ACTIVE' WHERE id=? AND state='FROZEN'
                        AND NOT EXISTS(SELECT 1 FROM shop_box_checks WHERE box=?)
                        """, p -> p.setString(1, box).setString(2, box));
            }
            return box == null ? null : UUID.fromString(box);
        }
        verdict(s, d, actor, returned ? "RETURN" : "DONE", TradeState.CANCEL);
        return d.box();
    }

    private static void verdict(SqlSession s, Deal d, String actor, String verdict, TradeState state) {
        String id = d.money().id().toString();
        advance(s, d, d.state(), state);
        s.update("INSERT INTO shop_box_reviews(op,reviewer,verdict) VALUES (?,?,?)",
                p -> p.setString(1, id).setString(2, actor).setString(3, verdict));
    }

    CompletableFuture<UUID> review(UUID op, String actor, boolean inserted) {
        return store.pool().writeAsync(s -> {
            var d = s.queryOne(SELECT + " WHERE op=? AND state='FROZEN_INSERT'",
                    p -> p.setString(1, op.toString()), ContainerJournal::read);
            if (d == null) throw new IllegalStateException("No uncertain deposit");
            verdict(s, d, actor, inserted ? "INSERTED" : "MISSING", inserted ? TradeState.PAYOUT : TradeState.REFUND);
            return d;
        }).thenCompose(d -> release(d, inserted ? TradeState.PAYOUT : TradeState.REFUND).thenApply(done -> d.box()));
    }

    CompletableFuture<Void> refundReviewed(UUID ticket) {
        return store.pool().readAsync(s -> s.queryOne(SELECT + " WHERE ticket=? AND state='CANCEL'",
                p -> p.setString(1, ticket.toString()), ContainerJournal::read))
                .thenCompose(d -> d == null ? completedFuture(null) : release(d, TradeState.CANCEL).thenAccept(v -> {}));
    }

    // 仅终局拒绝允许替换尝试号。保留原订单和序号，未确认的提交继续复用持久化回执号。
    CompletableFuture<UUID> retry(UUID op, String actor) {
        return store.pool().writeAsync(s -> {
            var d = s.queryOne(SELECT + " WHERE op=?", p -> p.setString(1, op.toString()), ContainerJournal::read);
            var next = d == null ? null : d.state().unblocked();
            if (d == null || next == null) throw new IllegalStateException("No rejected payment");
            boolean payout = next == TradeState.PAYOUT;
            UUID previous = payout ? d.payout() : d.refund();
            UUID fresh = UUID.randomUUID();
            String sql = payout
                    ? "UPDATE shop_box_trades SET state=?,payout=? WHERE op=? AND state=? AND payout=? AND EXISTS(SELECT 1 FROM shop_escrow_journal WHERE op_id=? AND order_id=? AND state='REJECTED')"
                    : "UPDATE shop_box_trades SET state=?,refund=? WHERE op=? AND state=? AND refund=? AND EXISTS(SELECT 1 FROM shop_escrow_journal WHERE op_id=? AND order_id=? AND state='REJECTED')";
            check(s.update(sql, p -> p.setString(1, next.name()).setString(2, fresh.toString()).setString(3, op.toString())
                    .setString(4, d.state().name()).setString(5, previous.toString()).setString(6, previous.toString())
                    .setString(7, op.toString())));
            s.update("INSERT INTO shop_box_attempts(op,prior,attempt,actor) VALUES(?,?,?,?)",
                    p -> p.setString(1, op.toString()).setString(2, previous.toString())
                            .setString(3, fresh.toString()).setString(4, actor));
            return new Deal(d.money(), d.box(), d.goods(), d.ticket(), payout ? fresh : d.payout(), payout ? d.refund() : fresh, next);
        }).thenCompose(d -> release(d, d.state()).thenApply(v -> d.box()));
    }

    CompletableFuture<Void> recover() {
        return store.pool().readAsync(s -> s.queryList(SELECT +
                " WHERE state IN ('FUNDING','PAYOUT','REFUND','CANCEL','TAKING','INSERTING')",
                SqlSession.ParamBinder.NONE, ContainerJournal::read)).thenCompose(rows -> {
            var chain = CompletableFuture.<Void>completedFuture(null);
            for (var d : rows) chain = chain.thenCompose(v -> resume(d).handle((ok, error) -> {
                if (error != null) LOG.error("Container {} operation {} remains isolated", d.box(), d.money().id(), error);
                return null;
            }));
            return chain;
        });
    }

    private CompletableFuture<Boolean> resume(Deal d) {
        return switch (d.state()) {
            case PAYOUT, REFUND, CANCEL -> release(d, d.state());
            case FUNDING -> store.pool().readAsync(s -> s.queryOne(
                    "SELECT state FROM shop_escrow_journal WHERE op_id=? AND escrow_account=?",
                    p -> p.setString(1, d.money().id().toString()).setString(2, Account.CONTAINER.key()), r -> r.getString(1)))
                    .thenCompose(state -> {
                        if (state == null || state.equals("REJECTED")) return finish(d, TradeState.FUNDING);
                        if (!state.equals("SETTLED")) throw new IllegalStateException("Unconfirmed deposit");
                        return phase(d, TradeState.FUNDING, TradeState.CANCEL).thenCompose(v -> release(d, TradeState.CANCEL));
                    });
            default -> freeze(d).thenApply(v -> false);
        };
    }
}
