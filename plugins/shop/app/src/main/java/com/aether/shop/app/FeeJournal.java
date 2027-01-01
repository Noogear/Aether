package com.aether.shop.app;

import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.shop.api.ShopEscrow.Account;
import com.aether.shop.api.ShopEscrow.Fee;
import com.aether.shop.api.ShopEscrow.Result;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static java.util.concurrent.CompletableFuture.completedFuture;

/** 不可退非托管费用流水（直接入系统税户），与托管分户余额及顺序号完全隔离。 */
record FeeJournal(ShopSettlement shop, Set<Account> blocked) {
    private record Posting(Fee fee, UUID tx, String state) {}

    private static final String SELECT = """
            SELECT op_id,ledger_tx_id,escrow_account,order_id,currency_code,payer,amount_minor,state
            FROM shop_fee_journal
            """;

    CompletableFuture<Result> execute(Fee fee, Consumer<SqlSession> stage) {
        return shop.io().supply(() -> reserve(fee, stage)).thenCompose(posting -> {
            if (!posting.state().equals("RESERVED")) return completedFuture(result(posting));
            if (blocked.contains(fee.account())) {
                return shop.ledger().durableReceipt(posting.tx()).thenApplyAsync(receipt -> {
                    if (receipt == null) throw new IllegalStateException("Unresolved fee posting " + posting.tx());
                    return finish(posting, receipt);
                }, shop.io());
            }
            long limit = shop.ledger().currencies().require(fee.currency()).rules().maxBalanceMinor();
            return completedFuture(posting).thenCompose(p -> shop.ledger().submit(transfer(p, limit)))
                    .thenApplyAsync(outcome -> {
                        if (outcome instanceof TransferResult.Rejected rejected && rejected.error() == EconomyError.IDEMPOTENCY_CONFLICT) {
                            throw new IllegalStateException("Conflicting fee posting " + posting.tx());
                        }
                        return finish(posting, outcome);
                    }, shop.io()).whenComplete((v, error) -> {
                        if (error != null) blocked.add(fee.account());
                    });
        });
    }

    private Posting reserve(Fee fee, Consumer<SqlSession> stage) {
        return shop.journal().pool().writeTransaction(s -> {
            var existing = s.queryOne(SELECT + " WHERE op_id=?",
                    p -> p.setString(1, fee.operation().toString()), FeeJournal::read);
            if (existing != null) {
                if (!fee.equals(existing.fee())) throw new IllegalArgumentException("Conflicting fee request");
                return existing;
            }
            if (blocked.contains(fee.account())) throw new IllegalStateException("Escrow account suspended");
            stage.accept(s);
            shop.ledger().currencies().require(fee.currency());
            UUID tx = UUID.randomUUID();
            s.update("""
                    INSERT INTO shop_fee_journal(op_id,ledger_tx_id,escrow_account,order_id,currency_code,payer,
                      amount_minor,state,created_ms)
                    VALUES (?,?,?,?,?,?,?,'RESERVED',?)
                    """, p -> p.setString(1, fee.operation().toString()).setString(2, tx.toString())
                    .setString(3, fee.account().key()).setString(4, fee.orderId().toString())
                    .setString(5, fee.currency().code()).setString(6, fee.payer().toString())
                    .setLong(7, fee.amount()).setLong(8, System.currentTimeMillis()));
            return new Posting(fee, tx, "RESERVED");
        });
    }

    private static LedgerTransfer transfer(Posting posting, long limit) {
        var fee = posting.fee();
        var legs = List.of(
                new LedgerTransfer.Leg(AccountId.player(fee.payer()), fee.currency(), -fee.amount(), true, limit),
                new LedgerTransfer.Leg(AccountId.SYSTEM_TAX, fee.currency(), fee.amount(), false, Long.MAX_VALUE));
        return new LedgerTransfer(posting.tx(), fee.account().channel(), "AetherShop", fee.payer(), legs, fee.operation().toString());
    }

    private Result finish(Posting posting, TransferResult outcome) {
        if (!posting.tx().equals(outcome.txId())) throw new IllegalStateException("Different ledger transaction");
        String state = "REJECTED";
        if (outcome instanceof TransferResult.Committed paid) {
            if (!transfer(posting, Long.MAX_VALUE).deltas().equals(paid.deltas())) throw new IllegalStateException("Fee receipt mismatch");
            state = "SETTLED";
        }
        boolean committed = !state.equals("REJECTED");
        String finalState = state;
        shop.journal().pool().writeTransactionVoid(s -> {
            int count = s.update("UPDATE shop_fee_journal SET state=? WHERE op_id=? AND state='RESERVED'",
                    p -> p.setString(1, finalState).setString(2, posting.fee().operation().toString()));
            if (count != 1) throw new IllegalStateException("Concurrent fee change");
            OrderJournal.finish(s, shop.journal().items(), posting.fee().operation(), committed);
        });
        return new Result(posting.tx(), committed);
    }

    private static Result result(Posting posting) { return new Result(posting.tx(), !posting.state().equals("REJECTED")); }

    CompletableFuture<@org.jspecify.annotations.Nullable Boolean> reconcile(
            UUID op, com.aether.engine.runtime.KeyedCoalescer.Ordered<UUID> ordered) {
        return shop.journal().pool().readAsync(s -> s.queryOne(SELECT + " WHERE op_id=? AND state='RESERVED'",
                p -> p.setString(1, op.toString()), FeeJournal::read)).thenCompose(row -> {
            if (row == null) return completedFuture(null);
            return ordered.submit(row.fee().orderId(), () -> shop.ledger().durableReceipt(row.tx()).thenApplyAsync(receipt -> {
                if (receipt == null) return false;
                finish(row, receipt);
                return true;
            }, shop.io()));
        });
    }

    CompletableFuture<Void> recover(String after) {
        return shop.journal().pool().readAsync(s -> s.queryList(
                SELECT + " WHERE state='RESERVED' AND op_id>? ORDER BY op_id LIMIT 64",
                p -> p.setString(1, after), FeeJournal::read)).thenCompose(rows -> {
            if (rows.isEmpty()) return completedFuture(null);
            CompletableFuture<Void> chain = completedFuture(null);
            for (var row : rows) {
                chain = chain.thenCompose(v -> shop.ledger().durableReceipt(row.tx()).thenAcceptAsync(paid -> {
                    finish(row, paid != null ? paid : new TransferResult.Rejected(row.tx(), EconomyError.STORAGE_BUSY, "No durable posting"));
                }, shop.io()).exceptionally(error -> {
                    blocked.add(row.fee().account());
                    LoggerFactory.getLogger(FeeJournal.class).error("Fee recovery failed {}", row.tx(), error);
                    return null;
                }));
            }
            return chain.thenCompose(v -> recover(rows.getLast().fee().operation().toString()));
        });
    }

    private static Posting read(SqlRow row) {
        var fee = new Fee(UUID.fromString(row.getString(1)), Account.fromKey(row.getString(3)),
                UUID.fromString(row.getString(4)), CurrencyId.of(row.getString(5)),
                UUID.fromString(row.getString(6)), row.getLong(7));
        return new Posting(fee, UUID.fromString(row.getString(2)), row.getString(8));
    }
}
