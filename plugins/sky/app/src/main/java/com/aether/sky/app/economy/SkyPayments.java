package com.aether.sky.app.economy;

import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.sky.app.storage.SkySchema;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.function.Supplier;

/** Charges routed accounts, reverses exact legs on failure, formats currency, and aggregates modifiers. */
public final class SkyPayments implements IslandModifierService {
    record Receipt(LedgerTransfer reversal, LocalDate dayUtc, UUID actor, long islandRefundMinor) {}

    record PendingRefund(String key, String refundId, String actor, String currencyCode, String day) {
        static PendingRefund create(UUID id, UUID payer, CurrencyId coin) {
            return new PendingRefund("refund/" + id, reversalId(id).toString(), payer.toString(), coin.code(),
                    LocalDate.now(ZoneOffset.UTC).toString());
        }

        CompletableFuture<Void> prepare(SkySchema s, String reason) {
            return s.db.writeVoidAsync(session -> session.update(
                    "INSERT INTO " + s.pendingRefunds + "(tx_id,refund_id,actor_uuid,currency_code,legs_spec,day_utc,"
                            + "attempts,created_at,stage,reason) VALUES(?,?,?,?,'',?,0,?,'OPEN',?)",
                    p -> p.setString(1, key).setString(2, refundId).setString(3, actor).setString(4, currencyCode)
                            .setString(5, day).setLong(6, System.currentTimeMillis()).setString(7, reason)));
        }

        void delivered(SkySchema s, SqlSession session) {
            int changed = session.update("DELETE FROM " + s.pendingRefunds + " WHERE tx_id=? AND stage<>'REFUND'",
                    p -> p.setString(1, key));
            if (changed != 1) throw new IllegalStateException("Missing charge intent " + key);
        }

        CompletableFuture<Boolean> transition(SkySchema s, String stage) {
            return s.db.writeAsync(session -> session.update("UPDATE " + s.pendingRefunds
                            + " SET stage=? WHERE tx_id=? AND stage<>'REFUND'",
                    p -> p.setString(1, stage).setString(2, key)) == 1);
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
            return new Receipt(transfer, LocalDate.parse(day), payer, islandAmount);
        }
    }

    private final AetherPlugin plugin;
    private final BackgroundIoExecutor lane;
    private final Supplier<CurrencyId> currencySupplier;
    private final AetherRegistry<Provider> modifiers = AetherRegistry.create("sky_modifiers");
    private volatile @Nullable SkySchema schema;

    public SkyPayments(AetherPlugin plugin, Supplier<CurrencyId> currencySupplier) {
        this.plugin = plugin;
        this.currencySupplier = currencySupplier;
        lane = plugin.io(BackgroundIoExecutor.IoDomain.DATABASE);
    }

    public void attachSchema(SkySchema schema) {
        schema.db.writeTransactionVoid(session -> {
            session.execute("UPDATE " + schema.pendingRefunds + " SET stage='REFUND' WHERE stage='OPEN'");
            session.forEachRow("SELECT tx_id,reason FROM " + schema.pendingRefunds + " WHERE stage='EXTERNAL'",
                    SqlSession.ParamBinder.NONE, r -> plugin.getSLF4JLogger().warn(
                            "Interrupted external delivery {} ({}), reconcile before refund", r.getString(1), r.getString(2)));
        });
        this.schema = schema;
    }

    public CurrencyId currency() { return currencySupplier.get(); }

    public String format(long minor) { return format(minor, null); }

    private @Nullable CurrencySpec spec(@Nullable CurrencyId override) {
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        return ledger == null ? null : ledger.currencies().find(override != null ? override : currency());
    }

    public String format(long minor, @Nullable CurrencyId override) {
        CurrencySpec spec = spec(override);
        return spec != null ? spec.format(minor) : MoneyMath128.formatMinor(minor, 2);
    }

    public String formatPlain(long minor, @Nullable CurrencyId override) {
        CurrencySpec spec = spec(override);
        return MoneyMath128.formatMinor(minor, spec != null ? spec.scale() : 2);
    }

    public long parse(String input) { return parse(input, null); }

    public long parse(String input, @Nullable CurrencyId override) {
        CurrencySpec spec = spec(override);
        if (spec == null) throw new SkyProblem("errors.economy");
        return MoneyMath128.parseMinor(input, spec.scale());
    }

    @Override
    public Registration register(String providerId, Provider provider) {
        return modifiers.register(providerId, provider);
    }

    @Override
    public long total(UUID id, String key, long base) {
        long result = base;
        Provider[] snapshot = modifiers.valuesArray(Provider[]::new);
        for (Provider provider : snapshot) {
            result = MoneyMath128.saturatingAdd(result, provider.bonus(id, key));
        }
        return result;
    }

    @Override
    public double multiplier(UUID id, String key) {
        double result = 1.0;
        Provider[] snapshot = modifiers.valuesArray(Provider[]::new);
        for (Provider provider : snapshot) {
            double factor = provider.factor(id, key);
            if (!Double.isFinite(factor) || factor < 0.0) {
                throw new IllegalStateException("Invalid island modifier factor for " + key + ": " + factor);
            }
            result *= factor;
        }
        return result;
    }

    public <T> CompletableFuture<T> spend(UUID payer, @Nullable Island island, long amount, @Nullable CurrencyId override,
                                           String reason, Function<UUID, CompletableFuture<T>> work) {
        UUID id = UUID.randomUUID();
        return execute(id, payer, island, amount, override, reason, true, ignored -> work.apply(id));
    }

    /** The supplied SQL operation must run in the same transaction that delivers the purchase. */
    public <T> CompletableFuture<T> purchase(UUID payer, @Nullable Island island, long amount, @Nullable CurrencyId override,
                                              String reason, Function<SqlSession.SqlVoidWork, CompletableFuture<T>> work) {
        return execute(UUID.randomUUID(), payer, island, amount, override, reason, false, work);
    }

    private <T> CompletableFuture<T> execute(UUID tx, UUID payer, @Nullable Island island, long amount, @Nullable CurrencyId override,
                                              String reason, boolean external,
                                              Function<SqlSession.SqlVoidWork, CompletableFuture<T>> work) {
        if (amount < 0L) throw new IllegalArgumentException("Negative cost");
        boolean hasListeners = SkyEvents.Operation.getHandlerList().getRegisteredListeners().length > 0;
        CurrencyId cur = override != null ? override : currency();
        CompletableFuture<UUID> gate = hasListeners
                ? plugin.scheduler().supplyGlobal(() -> authorize(tx, payer, island, cur, amount, reason))
                : CompletableFuture.completedFuture(tx);
        if (amount == 0L) return gate.thenCompose(id -> work.apply(session -> {}));
        return gate.thenCompose(id -> {
            var s = java.util.Objects.requireNonNull(schema);
            var ledger = AetherServiceHub.find(EconomyLedgerService.class);
            if (ledger == null) throw new SkyProblem("errors.economy");
            long max = ledger.currencies().require(cur).rules().maxBalanceMinor();
            var row = PendingRefund.create(id, payer, cur);
            var context = new LedgerRoutingPolicy.Context(id, TxChannel.ISLAND_BANK, "AetherSky", reason);
            var request = new LedgerRoutingPolicy.RoutingRequest(context, payer, payer, island == null ? null : island.id(), cur, amount);
            return row.prepare(s, reason).thenComposeAsync(v -> {
                var result = ledger.routeExpense(request);
                if (result instanceof TransferResult.Rejected denied) {
                    return s.db.writeVoidAsync(session -> row.delivered(s, session))
                            .thenCompose(ignored -> CompletableFuture.failedFuture(new SkyProblem("errors.charge", denied.error())));
                }
                var paid = (TransferResult.Committed) result;
                boolean treasury = paid.deltas().keySet().stream().anyMatch(key -> key.account().type() == AccountId.Type.ISLAND);
                var delivery = ledger.confirm(paid).thenCompose(ignored -> flushBank(treasury))
                        .thenCompose(ignored -> external ? deliverExternal(s, row, work)
                                : work.apply(session -> row.delivered(s, session)))
                        .exceptionallyCompose(ex -> refund(s, ledger, row, row.recover(paid, max), ex));
                return external ? delivery.thenCompose(value -> acknowledge(s, row, value)) : delivery;
            }, lane);
        });
    }

    private <T> CompletableFuture<T> deliverExternal(SkySchema s, PendingRefund row,
                                                      Function<SqlSession.SqlVoidWork, CompletableFuture<T>> work) {
        return row.transition(s, "EXTERNAL").thenCompose(active -> {
            if (!active) throw new IllegalStateException("Missing charge intent " + row.key());
            return work.apply(session -> {});
        });
    }

    private <T> CompletableFuture<T> acknowledge(SkySchema s, PendingRefund row, T result) {
        return s.db.writeVoidAsync(session -> row.delivered(s, session)).handle((v, error) -> {
            if (error != null) plugin.getSLF4JLogger().error("Delivered charge {} needs reconciliation", row.key(), error);
            return result;
        });
    }

    private static UUID authorize(UUID tx, UUID payer, @Nullable Island island, CurrencyId cur, long amount, String reason) {
        var event = new SkyEvents.Operation(tx.toString(), payer, island, cur, amount, reason);
        if (!event.callEvent()) {
            String msg = event.cancelReason();
            throw msg == null || msg.isBlank() ? new SkyProblem("errors.cancelled") : new SkyProblem(msg);
        }
        return tx;
    }

    private static UUID reversalId(UUID id) {
        return UUID.nameUUIDFromBytes(("sky-refund/" + id).getBytes(StandardCharsets.UTF_8));
    }

    private static CompletableFuture<Integer> flushBank(boolean treasury) {
        if (!treasury) return CompletableFuture.completedFuture(0);
        var bank = AetherServiceHub.find(IslandBankService.class);
        if (bank == null) throw new SkyProblem("errors.economy");
        return bank.flushContributions();
    }

    private <T> CompletableFuture<T> refund(SkySchema s, EconomyLedgerService ledger, PendingRefund row,
                                              Receipt receipt, Throwable failure) {
        return row.transition(s, "REFUND").thenCompose(pending -> pending
                ? settle(s, ledger, receipt) : CompletableFuture.completedFuture(null)).handle((v, ex) -> {
            if (ex != null) {
                var id = receipt.reversal().txId();
                plugin.getSLF4JLogger().error("Refund {} requires recovery", id, ex);
                var error = new SkyProblem("errors.refund", id);
                error.addSuppressed(ex);
                error.initCause(failure);
                throw error;
            }
            throw new CompletionException(failure);
        });
    }

    private static CompletableFuture<Void> settle(SkySchema s, EconomyLedgerService ledger, Receipt receipt) {
        var transfer = receipt.reversal();
        return ledger.submit(transfer).thenCompose(result -> {
            if (result instanceof TransferResult.Rejected denied) throw new SkyProblem("errors.charge", denied.error());
            if (receipt.islandRefundMinor() > 0L) {
                var bank = AetherServiceHub.find(IslandBankService.class);
                if (bank == null) throw new SkyProblem("errors.economy");
                for (var leg : transfer.legs()) {
                    if (leg.account().type() == AccountId.Type.ISLAND) {
                        bank.expenseRefunded(transfer.txId(), UUID.fromString(leg.account().ownerKey()),
                                receipt.actor(), leg.deltaMinor(), receipt.dayUtc());
                    }
                }
            }
            return flushBank(receipt.islandRefundMinor() > 0L);
        }).thenCompose(v -> s.db.writeVoidAsync(session -> session.update(
                "DELETE FROM " + s.pendingRefunds + " WHERE tx_id=?", p -> p.setString(1, transfer.note()))));
    }

    public void retryPendingRefunds() {
        SkySchema s = schema;
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (s == null || ledger == null) return;
        var rows = s.db.read(session -> session.queryList(
                "SELECT tx_id,refund_id,actor_uuid,currency_code,day_utc FROM " + s.pendingRefunds + " WHERE stage='REFUND'",
                SqlSession.ParamBinder.NONE,
                r -> new PendingRefund(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5))));
        for (var row : rows) {
            try {
                retryOne(s, ledger, row);
            } catch (IllegalStateException | IllegalArgumentException ex) {
                plugin.getSLF4JLogger().error("Cannot prepare pending refund {}: {}", row.key(), ex.getMessage(), ex);
                recordRefundFailure(s, row.key(), "pending: " + ex.getMessage());
            }
        }
    }

    private void recordRefundFailure(SkySchema s, String txId, String error) {
        s.db.writeVoidAsync(session -> session.update(
                "UPDATE " + s.pendingRefunds + " SET attempts=attempts+1,last_error=? WHERE tx_id=?",
                p -> p.setString(1, error).setString(2, txId))).exceptionally(ex -> {
            plugin.getSLF4JLogger().error("Failed to update refund attempt {}", txId, ex);
            return null;
        });
    }

    private void retryOne(SkySchema s, EconomyLedgerService ledger, PendingRefund row) {
        var spec = ledger.currencies().require(CurrencyId.of(row.currencyCode()));
        ledger.durableReceipt(row.chargeId()).thenCompose(paid ->
                settle(s, ledger, row.recover(paid, spec.rules().maxBalanceMinor()))).exceptionally(ex -> {
            plugin.getSLF4JLogger().error("Refund {} still pending", row.key(), ex);
            recordRefundFailure(s, row.key(), ex.toString());
            return null;
        });
    }
}
