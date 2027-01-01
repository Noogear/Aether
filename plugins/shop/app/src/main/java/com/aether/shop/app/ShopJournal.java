package com.aether.shop.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import com.aether.gameplay.economy.TransferResult.Committed;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.gameplay.player.ItemTransferLedger.State;
import com.aether.shop.api.MarketQuote.Side;
import com.aether.shop.app.ShopIntent.Ids;
import com.aether.shop.app.ShopIntent.Order;
import com.aether.shop.app.ShopIntent.Phase;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** 所有方法由数据库工作线程调用。每个资金或物品副作用前都先提交可恢复的本地状态。 */
record ShopJournal(DatabasePool pool, ItemTransferLedger items, WorthIndex index) {
    private record Outcome(ShopIntent intent, List<WorthIndex.Change> changes) {}
    private static final String SELECT = """
            SELECT op_id, ledger_tx_id, refund_tx_id, withdrawal_ticket_id, delivery_ticket_id,
                   player_uuid, kind, item_sample_b64, quantity, state FROM shop_tx_intents
            """;

    ShopIntent begin(Order order, @Nullable UUID held) {
        var quote = order.quote();
        return pool.writeTransaction(s -> {
            var player = quote.player();
            var op = quote.operation();
            boolean buy = quote.side() == Side.BUY;
            var ticket = held;
            String bundle = order.bundlePayload();
            if (held != null) {
                if (buy) throw new IllegalArgumentException("Cannot buy with a staged item");
                items.consumeHeld(s, held, player, op.toString(), "basket", bundle);
            } else if (!buy) {
                ticket = items.reserve(s, player, op.toString(), "sell", bundle);
            }
            String withdrawal = Objects.toString(ticket, null);
            var phase = buy ? Phase.INIT : held == null ? Phase.TAKING_ITEM : Phase.HELD;
            s.update("""
                    INSERT INTO shop_tx_intents(op_id,ledger_tx_id,refund_tx_id,kind,player_uuid,island_id,
                       product_id,expected_version,funding,item_sample_b64,quantity,withdrawal_ticket_id,state,updated_ms,plan_id)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, p -> p.setString(1, op.toString()).setString(2, UUID.randomUUID().toString())
                    .setString(3, UUID.randomUUID().toString()).setString(4, quote.side().name()).setString(5, player.toString())
                    .setString(6, Objects.toString(order.island(), null)).setString(7, quote.product())
                    .setString(8, quote.catalogEpoch().toString()).setString(9, quote.funding().name())
                    .setString(10, order.sample()).setInt(11, quote.quantity()).setString(12, withdrawal)
                    .setString(13, phase.name()).setLong(14, System.currentTimeMillis()).setString(15, quote.planId()));
            order.resources().reserve(s, order);
            ShopRewards.stage(s, quote, order.rewards());
            quote.amounts().forEach((coin, amount) -> s.update("INSERT INTO shop_prices(op_id,currency,total) VALUES (?,?,?)",
                    p -> p.setString(1, op.toString()).setString(2, coin.code()).setLong(3, amount)));
            return load(s, op);
        });
    }

    void freezeWithdrawal(ShopIntent intent) {
        pool.writeTransactionVoid(s -> {
            UUID id = Objects.requireNonNull(intent.ids().withdrawal());
            if (!items.freeze(s, id)) throw new IllegalStateException("Missing withdrawal " + id);
            MarketResources.finish(s, intent, false);
            ShopRewards.settled(s, intent, false);
            change(s, intent, Phase.FROZEN, null);
        });
    }

    ShopIntent taken(ShopIntent intent, boolean removed) {
        return pool.writeTransaction(s -> {
            if (intent.phase() != Phase.TAKING_ITEM) throw new IllegalStateException("Unexpected withdrawal");
            UUID id = Objects.requireNonNull(intent.ids().withdrawal());
            if (removed) {
                items.consumeWithdrawal(s, id, intent.player(), intent.op().toString(), "sell", intent.bundlePayload());
            } else if (!items.transition(s, id, State.TAKING, State.VOID, intent.player().toString())) {
                throw new IllegalStateException("Missing withdrawal " + id);
            }
            if (!removed) {
                MarketResources.finish(s, intent, false);
                ShopRewards.settled(s, intent, false);
            }
            return change(s, intent, removed ? Phase.HELD : Phase.ROLLED_BACK, null);
        });
    }

    void paying(ShopIntent intent, LedgerTransfer transfer) {
        if (intent.phase() != (intent.buying() ? Phase.INIT : Phase.HELD)) {
            throw new IllegalStateException("Not ready for payment " + intent.op());
        }
        if (!intent.ids().tx().equals(transfer.txId())) throw new IllegalArgumentException("Mismatched transaction");
        pool.writeTransactionVoid(s -> {
            verifyPrices(s, intent, transfer.deltas());
            change(s, intent, Phase.PAYING, null);
            transfer.deltas().forEach((key, delta) -> s.update(
                    "INSERT INTO shop_postings(op_id,account_type,owner_key,currency,delta) VALUES (?,?,?,?,?)",
                    p -> p.setString(1, intent.op().toString()).setInt(2, key.account().type().code())
                            .setString(3, key.account().ownerKey()).setString(4, key.currency().code()).setLong(5, delta)));
        });
    }

    private static void verifyPrices(SqlSession s, ShopIntent intent, Map<BalanceKey, Long> deltas) {
        var totals = new Object2LongOpenHashMap<CurrencyId>();
        s.forEachRow("SELECT currency,total FROM shop_prices WHERE op_id=?", p -> p.setString(1, intent.op().toString()),
                row -> totals.put(CurrencyId.of(row.getString(1)), row.getLong(2)));
        var counterparty = intent.buying() ? AccountId.SYSTEM_SINK : AccountId.SYSTEM_FAUCET;
        for (var key : deltas.keySet()) {
            if (!totals.containsKey(key.currency())) throw new IllegalStateException("Unexpected currency " + intent.op());
        }
        for (var price : totals.object2LongEntrySet()) {
            long expected = intent.buying() ? price.getLongValue() : -price.getLongValue();
            if (deltas.getOrDefault(new BalanceKey(counterparty, price.getKey()), 0L) != expected) {
                throw new IllegalStateException("Price mismatch " + intent.op());
            }
        }
    }

    /** 校验原单和逐币种账户分录，返回可在金库核销后执行的本地提交操作。 */
    Supplier<ShopIntent> verifiedSettlement(ShopIntent intent, Committed receipt) {
        if (intent.phase() != Phase.PAYING && intent.phase() != Phase.PENDING_RECONCILE) {
            throw new IllegalStateException("Not pending payment " + intent.op());
        }
        verify(intent, receipt);
        return () -> finish(intent, true);
    }

    void verify(ShopIntent intent, Committed receipt) {
        var expected = pool.read(s -> {
            var result = new Object2LongOpenHashMap<BalanceKey>();
            s.forEachRow("SELECT account_type,owner_key,currency,delta FROM shop_postings WHERE op_id=?",
                    p -> p.setString(1, intent.op().toString()), r -> {
                        var account = new AccountId(AccountId.Type.fromCode(r.getInt(1)), r.getString(2));
                        result.put(new BalanceKey(account, CurrencyId.of(r.getString(3))), r.getLong(4));
                    });
            verifyPrices(s, intent, result);
            return result;
        });
        if (expected.isEmpty() || !intent.ids().tx().equals(receipt.txId()) || !expected.equals(receipt.deltas())) {
            throw new IllegalStateException("Conflicting receipt " + intent.op());
        }
    }

    ShopIntent rollback(ShopIntent intent) {
        return switch (intent.phase()) {
            case INIT, HELD, PAYING, PENDING_RECONCILE -> finish(intent, false);
            default -> throw new IllegalStateException("Invalid rollback " + intent.op());
        };
    }

    private ShopIntent finish(ShopIntent intent, boolean paid) {
        var outcome = pool.writeTransaction(s -> {
            UUID ticket = null;
            if (paid && intent.buying()) {
                ticket = items.issueReady(s, intent.player(), intent.op().toString(), "purchase", intent.bundlePayload());
            } else if (!paid && !intent.buying()) {
                ticket = items.issueReady(s, intent.player(), intent.op().toString(), "return", intent.bundlePayload());
            }
            MarketResources.finish(s, intent, paid);
            ShopRewards.settled(s, intent, paid);
            return new Outcome(change(s, intent, paid ? Phase.SETTLED : Phase.ROLLED_BACK, ticket),
                    WorthIndex.changes(s, intent.op()));
        });
        index.publish(outcome.changes(), paid, intent.buying());
        return outcome.intent();
    }

    ShopIntent startRefund(UUID op, String reviewer) {
        return pool.writeTransaction(s -> {
            var intent = load(s, op);
            if (intent.phase() != Phase.SETTLED || !intent.buying()
                    || !items.transition(s, Objects.requireNonNull(intent.ids().delivery()), State.READY, State.REVOKING, reviewer)) {
                throw new IllegalStateException("Only an unclaimed purchase can be refunded");
            }
            s.update("UPDATE shop_tx_intents SET reviewer=? WHERE op_id=?",
                    p -> p.setString(1, reviewer).setString(2, op.toString()));
            return change(s, intent, Phase.REFUNDING, null);
        });
    }

    ShopIntent refundOutcome(ShopIntent intent, boolean refunded) {
        var outcome = pool.writeTransaction(s -> {
            var ticket = Objects.requireNonNull(intent.ids().delivery());
            var target = refunded ? State.VOID : State.READY;
            if (intent.phase() != Phase.REFUNDING || !items.transition(s, ticket, State.REVOKING, target, "shop-refund")) {
                throw new IllegalStateException("Lost refund reservation " + intent.op());
            }
            if (refunded) {
                MarketResources.finish(s, intent, false);
                ShopRewards.settled(s, intent, false);
            }
            return new Outcome(change(s, intent, refunded ? Phase.ROLLED_BACK : Phase.SETTLED, null),
                    WorthIndex.changes(s, intent.op()));
        });
        index.publish(outcome.changes(), false, false);
        return outcome.intent();
    }

    record Review(boolean applied, @Nullable UUID box) {}

    Review review(UUID ticket, boolean give, String reviewer) {
        return pool.writeTransaction(s -> {
            if (!items.transition(s, ticket, State.FROZEN, give ? State.READY : State.DONE, reviewer)) return new Review(false, null);
            var box = ContainerJournal.reviewedTake(s, ticket, reviewer, give);
            if (!give) {
                MarketResources.delivered(s, ticket);
                ShopRewards.delivered(s, ticket);
            }
            s.update("""
                    UPDATE shop_tx_intents SET state='ROLLED_BACK',reviewer=?,updated_ms=?
                    WHERE withdrawal_ticket_id=? AND state='FROZEN'
                    """, p -> p.setString(1, reviewer).setLong(2, System.currentTimeMillis()).setString(3, ticket.toString()));
            return new Review(true, box);
        });
    }

    void mark(ShopIntent intent, Phase phase) {
        boolean interrupted = intent.phase() == Phase.TAKING_ITEM && phase == Phase.FROZEN;
        boolean pending = intent.phase() == Phase.PAYING && phase == Phase.PENDING_RECONCILE;
        if (!interrupted && !pending) throw new IllegalStateException("Invalid recovery transition");
        pool.writeTransactionVoid(s -> {
            if (interrupted) {
                MarketResources.finish(s, intent, false);
                ShopRewards.settled(s, intent, false);
            }
            change(s, intent, phase, null);
        });
    }

    boolean delivery(UUID ticket, String actor, boolean given) {
        return pool.writeTransaction(s -> {
            if (!items.transition(s, ticket, State.GIVING, given ? State.DONE : State.READY, actor)) {
                throw new IllegalStateException("Lost delivery " + ticket);
            }
            if (given) {
                MarketResources.delivered(s, ticket);
                ShopRewards.delivered(s, ticket);
            }
            return given;
        });
    }

    private static ShopIntent change(SqlSession s, ShopIntent intent, Phase target, @Nullable UUID delivery) {
        long now = System.currentTimeMillis();
        int count = s.update("""
                UPDATE shop_tx_intents SET state=?,delivery_ticket_id=COALESCE(?,delivery_ticket_id),updated_ms=?,
                  settled_ms=CASE WHEN ?='SETTLED' THEN COALESCE(settled_ms,?) ELSE settled_ms END
                WHERE op_id=? AND state=?
                """, p -> p.setString(1, target.name()).setString(2, Objects.toString(delivery, null))
                .setLong(3, now).setString(4, target.name()).setLong(5, now)
                .setString(6, intent.op().toString()).setString(7, intent.phase().name()));
        if (count != 1) throw new IllegalStateException("Stale operation " + intent.op());
        return load(s, intent.op());
    }

    ShopIntent load(UUID op) {
        return pool.read(s -> load(s, op));
    }

    private static ShopIntent load(SqlSession s, UUID op) {
        return Objects.requireNonNull(s.queryOne(SELECT + " WHERE op_id=?", p -> p.setString(1, op.toString()),
                ShopJournal::read), "Unknown operation");
    }

    @Nullable ShopIntent awaitingReceipt(UUID op) {
        return pool.read(s -> s.queryOne(SELECT + " WHERE op_id=? AND state IN ('PENDING_RECONCILE','REFUNDING')",
                p -> p.setString(1, op.toString()), ShopJournal::read));
    }

    boolean islandCharge(UUID op) {
        return pool.read(s -> s.queryOne("SELECT 1 FROM shop_postings WHERE op_id=? AND account_type=? LIMIT 1",
                p -> p.setString(1, op.toString()).setInt(2, AccountId.Type.ISLAND.code()), r -> true) != null);
    }

    List<ShopIntent> pending(String cursor) {
        return pool.read(s -> s.queryList(SELECT + """
                WHERE state IN ('INIT','TAKING_ITEM','HELD','PAYING','PENDING_RECONCILE','REFUNDING')
                AND op_id>? ORDER BY op_id LIMIT 64
                """, p -> p.setString(1, cursor), ShopJournal::read));
    }

    private static ShopIntent read(SqlRow row) {
        var ids = new Ids(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2)),
                UUID.fromString(row.getString(3)), optionalId(row.nullableString(4)), optionalId(row.nullableString(5)));
        return new ShopIntent(ids, UUID.fromString(row.getString(6)), Side.valueOf(row.getString(7)),
                row.getString(8), row.getInt(9), Phase.valueOf(row.getString(10)));
    }

    private static @Nullable UUID optionalId(@Nullable String value) {
        return value == null ? null : UUID.fromString(value);
    }
}
