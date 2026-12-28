package com.aether.sky.app.economy;

import com.aether.core.db.SqlSession;
import com.aether.core.db.UncheckedSqlException;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.app.storage.SkySchema;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

/** Durable charge and reversal identity, shared by delivery and crash recovery. */
record ChargeIntent(String key, String refundId, String actor, String currencyCode) {
    static final int PAGE = 64;

    record Receipt(LedgerTransfer reversal, UUID chargeId, UUID actor, long islandRefundMinor) {}

    private static UUID reversalId(UUID id) {
        return UUID.nameUUIDFromBytes(("sky-refund/" + id).getBytes(StandardCharsets.UTF_8));
    }

    static List<ChargeIntent> pending(SqlSession session, SkySchema schema, String after) {
        return session.queryList("SELECT tx_id,refund_id,actor_uuid,currency_code FROM " + schema.pendingRefunds
                        + " WHERE stage IN ('UNCONFIRMED','REFUND') AND tx_id>? ORDER BY tx_id LIMIT " + PAGE,
                p -> p.setString(1, after),
                r -> new ChargeIntent(r.getString(1), r.getString(2), r.getString(3), r.getString(4)));
    }

    static ChargeIntent create(UUID id, UUID payer, CurrencyId coin) {
        return new ChargeIntent("refund/" + id, reversalId(id).toString(), payer.toString(), coin.code());
    }

    CompletableFuture<Void> prepare(SkySchema s, String reason) {
        return s.db.writeVoidAsync(session -> session.update(
                "INSERT INTO " + s.pendingRefunds + "(tx_id,refund_id,actor_uuid,currency_code,"
                        + "attempts,created_at,stage,reason) VALUES(?,?,?,?,0,?,'OPEN',?)",
                p -> p.setString(1, key).setString(2, refundId).setString(3, actor).setString(4, currencyCode)
                        .setLong(5, System.currentTimeMillis()).setString(6, reason)));
    }

    void delivered(SkySchema s, SqlSession session) {
        int changed = session.update("DELETE FROM " + s.pendingRefunds + " WHERE tx_id=? AND stage<>'REFUND'",
                p -> p.setString(1, key));
        if (changed != 1) throw new IllegalStateException("Missing charge intent " + key);
    }

    CompletableFuture<Boolean> transition(SkySchema s, String stage, WriteBehindBatcher<Runnable> retries) {
        return write(s, retries, session -> session.update("UPDATE " + s.pendingRefunds
                        + " SET stage=? WHERE tx_id=? AND stage<>'REFUND'",
                p -> p.setString(1, stage).setString(2, key)) == 1);
    }

    CompletableFuture<Void> discardUnconfirmed(SkySchema schema) {
        return schema.db.writeVoidAsync(session -> {
            int removed = session.update("DELETE FROM " + schema.pendingRefunds + " WHERE tx_id=? AND stage='UNCONFIRMED'",
                    p -> p.setString(1, key));
            if (removed != 1) throw new IllegalStateException("Missing receipt for confirmed debit " + key);
        });
    }

    CompletableFuture<Void> acknowledge(SkySchema schema, SqlSession.SqlVoidWork arrived,
                                         WriteBehindBatcher<Runnable> retries) {
        return write(schema, retries, session -> {
            arrived.execute(session);
            delivered(schema, session);
            return null;
        });
    }

    private static <T> CompletableFuture<T> write(SkySchema schema, WriteBehindBatcher<Runnable> retries,
                                                   SqlSession.SqlWork<T> change) {
        return schema.db.writeAsync(change).exceptionallyCompose(error -> {
            if (!(error instanceof UncheckedSqlException || error.getCause() instanceof UncheckedSqlException)) {
                return CompletableFuture.failedFuture(error);
            }
            var done = new CompletableFuture<T>();
            retries.enqueue(() -> {
                try {
                    done.complete(schema.db.writeTransaction(change));
                } catch (UncheckedSqlException transientFailure) {
                    throw transientFailure;
                } catch (RuntimeException invalid) {
                    done.completeExceptionally(invalid);
                }
            });
            return done;
        });
    }

    CompletableFuture<TransferResult> charge(SkySchema schema, WriteBehindBatcher<Runnable> retries,
                                              Supplier<TransferResult> debit,
                                              Function<TransferResult.Committed, CompletableFuture<Void>> confirm) {
        return CompletableFuture.completedFuture(null).thenApply(v -> debit.get())
                .thenCompose(result -> result instanceof TransferResult.Committed paid
                        ? confirm.apply(paid).thenApply(v -> result) : CompletableFuture.completedFuture(result))
                .exceptionallyCompose(error -> transition(schema, "UNCONFIRMED", retries)
                        .thenCompose(v -> CompletableFuture.failedFuture(error)));
    }

    UUID chargeId() {
        if (!key.startsWith("refund/")) throw new IllegalArgumentException("Invalid refund transaction");
        return UUID.fromString(key.substring("refund/".length()));
    }

    Receipt recover(TransferResult.@Nullable Committed paid, long maxBalance) {
        if (paid == null || !paid.txId().equals(chargeId())) throw new IllegalStateException("Missing charge for " + key);
        UUID id = reversalId(paid.txId());
        if (!id.equals(UUID.fromString(refundId))) throw new IllegalStateException("Mismatched refund id");
        UUID payer = UUID.fromString(actor);
        var legs = paid.refundLegs(CurrencyId.of(currencyCode), maxBalance);
        var transfer = new LedgerTransfer(id, TxChannel.ISLAND_BANK, "AetherSky", payer, legs, key);
        long islandAmount = 0;
        for (var leg : legs) {
            if (leg.account().type() == AccountId.Type.ISLAND) islandAmount += leg.deltaMinor();
        }
        return new Receipt(transfer, paid.txId(), payer, islandAmount);
    }
}
