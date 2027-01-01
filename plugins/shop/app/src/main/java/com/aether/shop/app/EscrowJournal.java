package com.aether.shop.app;

import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.shop.api.ShopEscrow;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 总账余额只能约束全体订单。单个订单的可用金额与版本在写事务内独立检查。 */
final class EscrowJournal implements ShopEscrow {
    private record Posting(Entry entry, UUID tx, String state) {}

    private static final String SELECT = """
            SELECT op_id,ledger_tx_id,escrow_account,order_id,order_seq,currency_code,delta_minor,state,kind,party,tax_minor,prior_bidder,prior_bid,seller,gross
            FROM shop_escrow_journal
            """;

    private final KeyedCoalescer.Ordered<UUID> ordered = new KeyedCoalescer.Ordered<>();
    private final ShopSettlement shop;
    private final Set<Account> blocked = ConcurrentHashMap.newKeySet();
    private final FeeJournal fees;
    private long generation;
    private int busy;

    EscrowJournal(ShopSettlement shop) {
        this.shop = shop;
        this.fees = new FeeJournal(shop, blocked);
    }

    boolean available(Account account) { return !blocked.contains(account); }

    @Override public CompletableFuture<Result> post(Entry entry) { return post(entry, s -> {}); }
    @Override public CompletableFuture<Result> chargeFee(Fee fee) { return chargeFee(fee, s -> {}); }

    CompletableFuture<Result> post(Entry entry, Consumer<SqlSession> stage) {
        return tracked(entry.order().id(), () -> execute(entry, stage));
    }

    CompletableFuture<Result> chargeFee(Fee fee, Consumer<SqlSession> stage) {
        return tracked(fee.orderId(), () -> fees.execute(fee, stage));
    }

    private <T> CompletableFuture<T> tracked(UUID key, Supplier<CompletableFuture<T>> task) {
        return ordered.submit(key, () -> {
            synchronized (this) {
                generation++;
                busy++;
            }
            return completedFuture(null).thenCompose(v -> task.get()).whenComplete((r, err) -> completed());
        });
    }

    private synchronized void completed() { busy--; }

    private CompletableFuture<Result> execute(Entry entry, Consumer<SqlSession> stage) {
        return shop.io().supply(() -> reserve(entry, stage)).thenCompose(posting -> {
            if (!posting.state().equals("RESERVED")) return completedFuture(result(posting));
            if (blocked.contains(entry.order().account())) {
                return shop.ledger().durableReceipt(posting.tx()).thenApplyAsync(receipt -> {
                    if (receipt == null) throw new IllegalStateException("Unresolved posting " + posting.tx());
                    return finish(posting, receipt);
                }, shop.io());
            }
            long max = shop.ledger().currencies().require(entry.order().currency()).rules().maxBalanceMinor();
            return completedFuture(posting).thenCompose(p -> shop.ledger().submit(transfer(p, max)))
                    .thenApplyAsync(outcome -> {
                        if (outcome instanceof TransferResult.Rejected rejected && rejected.error() == EconomyError.IDEMPOTENCY_CONFLICT) {
                            throw new IllegalStateException("Conflicting posting " + posting.tx());
                        }
                        return finish(posting, outcome);
                    }, shop.io()).whenComplete((v, error) -> {
                        if (error != null) blocked.add(entry.order().account());
                    });
        });
    }

    private Posting reserve(Entry entry, Consumer<SqlSession> stage) {
        return shop.journal().pool().writeTransaction(s -> {
            var existing = s.queryOne(SELECT + " WHERE op_id=?",
                    p -> p.setString(1, entry.operation().toString()), EscrowJournal::read);
            if (existing != null) {
                if (!entry.equals(existing.entry())) throw new IllegalArgumentException("Conflicting escrow request");
                return existing;
            }
            var order = entry.order();
            if (blocked.contains(order.account())) throw new IllegalStateException("Escrow account suspended");
            stage.accept(s);
            shop.ledger().currencies().require(order.currency());
            check(s, entry);
            var bid = entry.auction();
            UUID tx = UUID.randomUUID();
            s.update("""
                    INSERT INTO shop_escrow_journal(op_id,ledger_tx_id,escrow_account,order_id,order_seq,currency_code,
                      delta_minor,state,created_ms,kind,party,tax_minor,prior_bidder,prior_bid,seller,gross)
                    VALUES (?,?,?,?,?,?,?,'RESERVED',?,?,?,?,?,?,?,?)
                    """, p -> p.setString(1, entry.operation().toString()).setString(2, tx.toString())
                    .setString(3, order.account().key()).setString(4, order.id().toString())
                    .setLong(5, order.sequence()).setString(6, order.currency().code())
                    .setLong(7, entry.delta()).setLong(8, System.currentTimeMillis())
                    .setString(9, entry.kind().name()).setString(10, entry.party().toString())
                    .setLong(11, entry.tax())
                    .setString(12, bid == null || bid.previous() == null ? null : bid.previous().toString())
                    .setLong(13, bid == null ? 0 : bid.reserved())
                    .setString(14, bid == null ? null : bid.seller().toString()).setLong(15, entry.gross()));
            return new Posting(entry, tx, "RESERVED");
        });
    }

    private static void check(SqlSession s, Entry entry) {
        var order = entry.order();
        var valid = s.queryOne("""
                SELECT COUNT(*),COALESCE(SUM(delta_minor),0),(SELECT party FROM shop_escrow_journal j
                      WHERE j.order_id=t.order_id AND j.escrow_account=t.escrow_account AND j.state='SETTLED'
                        AND j.kind IN ('FUND','BID') ORDER BY order_seq DESC LIMIT 1),
                       MAX(currency_code),COALESCE(SUM(CASE WHEN state='RESERVED' THEN 1 ELSE 0 END),0)
                FROM shop_escrow_journal t WHERE escrow_account=? AND order_id=? AND state<>'REJECTED'
                """, p -> p.setString(1, order.account().key()).setString(2, order.id().toString()),
                r -> checkState(r, entry));
        if (!Boolean.TRUE.equals(valid)) throw new IllegalStateException("Invalid escrow balance or sequence " + order);
    }

    private static boolean checkState(SqlRow r, Entry entry) {
        var order = entry.order();
        if (r.getLong(1) != order.sequence()) return false;
        if (entry instanceof Entry.Fund) return true;
        if (order.sequence() == 0) return entry.auction() != null && entry.auction().reserved() == 0;
        if (r.getLong(5) != 0 || !order.currency().code().equals(r.getString(4))) return false;
        return checkBalance(entry, r.getLong(2), r.nullableString(3));
    }

    private static boolean checkBalance(Entry entry, long remaining, @Nullable String holder) {
        var bid = entry.auction();
        if (bid != null) return remaining == bid.reserved() && bid.previous() != null && bid.previous().toString().equals(holder);
        return entry instanceof Entry.Cancel
                ? entry.gross() == remaining && entry.party().toString().equals(holder)
                : entry.gross() <= remaining;
    }

    private static LedgerTransfer transfer(Posting posting, long limit) {
        var entry = posting.entry();
        var order = entry.order();
        var coin = order.currency();
        var legs = new ArrayList<LedgerTransfer.Leg>(4);
        if (entry.delta() != 0) legs.add(new LedgerTransfer.Leg(AccountId.system(order.account().key()), coin, entry.delta(), true, Long.MAX_VALUE));
        var bid = entry.auction();
        if (bid == null) {
            long playerDelta = entry instanceof Entry.Fund ? -entry.gross() : entry.gross() - entry.tax();
            legs.add(new LedgerTransfer.Leg(AccountId.player(entry.party()), coin, playerDelta, true, limit));
        } else {
            boolean repeat = entry.party().equals(bid.previous());
            if (bid.previous() != null && !repeat) {
                legs.add(new LedgerTransfer.Leg(AccountId.player(bid.previous()), coin, bid.reserved(), true, limit));
            }
            long debit = repeat ? entry.gross() - bid.reserved() : entry.gross();
            legs.add(new LedgerTransfer.Leg(AccountId.player(entry.party()), coin, -debit, true, limit));
            if (entry instanceof Entry.Buyout) {
                legs.add(new LedgerTransfer.Leg(AccountId.player(bid.seller()), coin, entry.gross() - entry.tax(), true, limit));
            }
        }
        if (entry.tax() > 0) legs.add(new LedgerTransfer.Leg(AccountId.SYSTEM_TAX, coin, entry.tax(), false, Long.MAX_VALUE));
        var channel = entry instanceof Entry.Cancel ? TxChannel.REFUND : order.account().channel();
        return new LedgerTransfer(posting.tx(), channel, "AetherShop", entry.party(), legs, entry.operation().toString());
    }

    private Result finish(Posting posting, TransferResult outcome) {
        if (!posting.tx().equals(outcome.txId())) throw new IllegalStateException("Different ledger transaction");
        String state = "REJECTED";
        if (outcome instanceof TransferResult.Committed paid) {
            if (!transfer(posting, Long.MAX_VALUE).deltas().equals(paid.deltas())) throw new IllegalStateException("Escrow receipt mismatch");
            state = posting.entry() instanceof Entry.Cancel ? "REFUNDED" : "SETTLED";
        }
        var done = new Posting(posting.entry(), posting.tx(), state);
        shop.journal().pool().writeTransactionVoid(s -> {
            int count = s.update("UPDATE shop_escrow_journal SET state=? WHERE op_id=? AND state='RESERVED'",
                    p -> p.setString(1, done.state()).setString(2, done.entry().operation().toString()));
            if (count != 1) throw new IllegalStateException("Concurrent escrow change");
            OrderJournal.finish(s, shop.journal().items(), done.entry().operation(), result(done).committed());
        });
        return result(done);
    }

    private static Result result(Posting posting) { return new Result(posting.tx(), !posting.state().equals("REJECTED")); }

    /** 运行中只认持久化回执。没有回执不能判失败，也不能重发扣款。 */
    CompletableFuture<Boolean> reconcile(UUID op) {
        return shop.journal().pool().readAsync(s -> s.queryOne(SELECT + " WHERE op_id=? AND state='RESERVED'",
                p -> p.setString(1, op.toString()), EscrowJournal::read)).thenCompose(row -> {
            if (row != null) {
                if (row.entry().order().account() == Account.CONTAINER) return completedFuture(false);
                return ordered.submit(row.entry().order().id(), () -> shop.ledger().durableReceipt(row.tx()).thenApplyAsync(receipt -> {
                    if (receipt == null) return false;
                    finish(row, receipt);
                    return true;
                }, shop.io()));
            }
            return fees.reconcile(op, ordered).thenCompose(handled -> handled != null ? completedFuture(handled) : shop.reconcile(op));
        });
    }

    CompletableFuture<ShopAudit.Report> recover() {
        return page("").thenCompose(v -> fees.recover("")).thenApplyAsync(v -> audit(), shop.io());
    }

    ShopAudit.Report audit() {
        long before;
        synchronized (this) {
            if (busy != 0) throw new IllegalStateException("Escrow transactions in progress");
            before = generation;
        }
        var report = ShopAudit.check(shop);
        synchronized (this) {
            if (generation != before) throw new IllegalStateException("Escrow changed during inspection");
            blocked.clear();
            blocked.addAll(report.blocked());
            return new ShopAudit.Report(report.issues(), Set.copyOf(blocked));
        }
    }

    private CompletableFuture<Void> page(String after) {
        return shop.journal().pool().readAsync(s -> s.queryList(
                SELECT + " WHERE state='RESERVED' AND op_id>? ORDER BY op_id LIMIT 64",
                p -> p.setString(1, after), EscrowJournal::read)).thenCompose(rows -> {
            if (rows.isEmpty()) return completedFuture(null);
            CompletableFuture<Void> chain = completedFuture(null);
            for (var row : rows) {
                chain = chain.thenCompose(v -> shop.ledger().durableReceipt(row.tx()).thenAcceptAsync(paid -> {
                    finish(row, paid != null ? paid : new TransferResult.Rejected(row.tx(), EconomyError.STORAGE_BUSY, "No durable posting"));
                }, shop.io()).exceptionally(error -> {
                    blocked.add(row.entry().order().account());
                    LoggerFactory.getLogger(EscrowJournal.class).error("Escrow recovery failed {}", row.tx(), error);
                    return null;
                }));
            }
            return chain.thenCompose(v -> page(rows.getLast().entry().operation().toString()));
        });
    }

    private static Posting read(SqlRow row) {
        var op = UUID.fromString(row.getString(1));
        var order = new Order(Account.fromKey(row.getString(3)), UUID.fromString(row.getString(4)),
                row.getLong(5), CurrencyId.of(row.getString(6)));
        var party = UUID.fromString(row.getString(10));
        long gross = row.getLong(15), tax = row.getLong(11);
        Entry entry = switch (Kind.valueOf(row.getString(9))) {
            case FUND -> new Entry.Fund(op, order, party, gross);
            case FILL -> new Entry.Fill(op, order, party, gross, tax);
            case CANCEL -> new Entry.Cancel(op, order, party, gross);
            case BID -> new Entry.Bid(op, order, party, gross, readAuction(row));
            case BUYOUT -> new Entry.Buyout(op, order, party, gross, tax, readAuction(row));
        };
        if (entry.delta() != row.getLong(7)) throw new IllegalStateException("Broken escrow delta");
        return new Posting(entry, UUID.fromString(row.getString(2)), row.getString(8));
    }

    private static Auction readAuction(SqlRow row) {
        String previous = row.nullableString(12);
        return new Auction(previous == null ? null : UUID.fromString(previous),
                row.getLong(13), UUID.fromString(row.getString(14)));
    }
}
