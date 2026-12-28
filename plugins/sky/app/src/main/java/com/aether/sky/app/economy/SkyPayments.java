package com.aether.sky.app.economy;

import com.aether.core.db.SqlSession;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.AetherRegistry;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.IslandModifierService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.config.SkyConfig.Economy;
import com.aether.sky.app.economy.ChargeIntent.Receipt;
import com.aether.sky.app.storage.SkySchema;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.function.Supplier;

/** Charges routed accounts, reverses exact legs on failure, formats currency, and aggregates modifiers. */
public final class SkyPayments implements IslandModifierService {
    private final KeyedCoalescer.SingleFlight<SkySchema> recovering = new KeyedCoalescer.SingleFlight<>();
    private final AetherPlugin plugin;
    private final BackgroundIoExecutor lane;
    private final Supplier<Economy> economy;
    private final AetherRegistry<Provider> modifiers = AetherRegistry.create("sky_modifiers");
    private volatile @Nullable SkySchema schema;
    private WriteBehindBatcher<Runnable> pendingWrites;

    public SkyPayments(AetherPlugin plugin, Supplier<Economy> economy) {
        this.plugin = plugin;
        this.economy = economy;
        lane = plugin.io(BackgroundIoExecutor.IoDomain.DATABASE);
    }

    public void attachSchema(SkySchema schema, ResourceScope scope) {
        schema.db.writeTransactionVoid(session -> {
            session.execute("UPDATE " + schema.pendingRefunds + " SET stage='UNCONFIRMED' WHERE stage='OPEN'");
            session.forEachRow("SELECT tx_id,reason FROM " + schema.pendingRefunds + " WHERE stage='EXTERNAL'",
                    SqlSession.ParamBinder.NONE, r -> plugin.getSLF4JLogger().warn(
                            "Interrupted external delivery {} ({}), reconcile before refund", r.getString(1), r.getString(2)));
        });
        pendingWrites = scope.own(new WriteBehindBatcher<>(lane, 1, 1, batch -> batch.getFirst().run(),
                error -> plugin.getSLF4JLogger().error("Sky payment state write pending", error)));
        scope.own(plugin.scheduler().runAsyncRepeating(2_000, 2_000, pendingWrites::flushIfPending));
        this.schema = schema;
    }

    public CurrencyId currency() { return economy.get().currency(); }

    public long preview(long amount) {
        if (amount == 0L) return 0L;
        var policy = economy.get();
        return policy.preview(amount, policy.failClosed() || AetherServiceHub.find(EconomyLedgerService.class) != null);
    }

    public CompletableFuture<Long> availableFundsAsync(UUID actor, @Nullable Island island) {
        return resolveAvailableFunds(currency(), actor, island);
    }

    static CompletableFuture<Long> resolveAvailableFunds(CurrencyId cur, UUID actor, @Nullable Island island) {
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (ledger == null) return CompletableFuture.completedFuture(0L);
        var wallet = ledger.balanceAsync(AccountId.player(actor), cur);
        if (island == null) return wallet;
        var bank = AetherServiceHub.find(IslandBankService.class);
        if (bank == null || !cur.equals(bank.currency())) return wallet;
        return wallet.thenCombine(bank.spendableAsync(island.id(), actor), Math::max);
    }

    public String format(long minor) { return format(minor, null); }

    private @Nullable CurrencySpec spec(@Nullable CurrencyId override) {
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        return ledger == null ? null : ledger.currencies().find(override != null ? override : currency());
    }

    public String format(long minor, @Nullable CurrencyId override) {
        CurrencySpec spec = spec(override);
        return spec != null ? spec.format(minor) : MoneyMath128.formatMinor(minor, 2);
    }

    public String formatPlain(long minor) {
        CurrencySpec spec = spec(null);
        return MoneyMath128.formatMinor(minor, spec != null ? spec.scale() : 2);
    }

    public long parse(String input) {
        CurrencySpec spec = spec(null);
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
                                           String reason, Function<UUID, CompletableFuture<T>> work,
                                           SqlSession.SqlVoidWork arrived) {
        UUID id = UUID.randomUUID();
        return execute(id, payer, island, amount, override, reason, arrived, ignored -> work.apply(id));
    }

    /** The supplied SQL operation must run in the same transaction that delivers the purchase. */
    public <T> CompletableFuture<T> purchase(UUID payer, @Nullable Island island, long amount, @Nullable CurrencyId override,
                                              String reason, Function<SqlSession.SqlVoidWork, CompletableFuture<T>> work) {
        return execute(UUID.randomUUID(), payer, island, amount, override, reason, null, work);
    }

    private <T> CompletableFuture<T> execute(UUID tx, UUID payer, @Nullable Island island, long amount, @Nullable CurrencyId override,
                                              String reason, SqlSession.@Nullable SqlVoidWork arrived,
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
            var row = ChargeIntent.create(id, payer, cur);
            var context = new LedgerRoutingPolicy.Context(id, TxChannel.ISLAND_BANK, "AetherSky", reason);
            var request = new LedgerRoutingPolicy.RoutingRequest(context, payer, payer, island == null ? null : island.id(), cur, amount);
            return row.prepare(s, reason).thenComposeAsync(v -> row.charge(s, pendingWrites,
                            () -> ledger.routeExpense(request), ledger::confirm), lane)
                    .thenCompose(result -> {
                        if (result instanceof TransferResult.Rejected denied) {
                            return row.acknowledge(s, session -> {}, pendingWrites)
                                    .thenCompose(ignored -> CompletableFuture.failedFuture(new SkyProblem("errors.charge", denied.error().message())));
                        }
                        var paid = (TransferResult.Committed) result;
                        boolean treasury = paid.deltas().keySet().stream().anyMatch(key -> key.account().type() == AccountId.Type.ISLAND);
                        var delivery = CompletableFuture.completedFuture(paid)
                                .thenCompose(receipt -> confirmBank(treasury, receipt))
                                .thenCompose(ignored -> arrived != null ? deliverExternal(s, row, work)
                                        : work.apply(session -> row.delivered(s, session)))
                                .exceptionallyCompose(ex -> refund(s, ledger, row, row.recover(paid, max), ex));
                        // A delivered purchase can only retry acknowledgement, never delivery or refund.
                        return arrived == null ? delivery : delivery.thenCompose(value ->
                                row.acknowledge(s, arrived, pendingWrites).thenApply(ignored -> value));
                    });
        });
    }

    private <T> CompletableFuture<T> deliverExternal(SkySchema s, ChargeIntent row,
                                                      Function<SqlSession.SqlVoidWork, CompletableFuture<T>> work) {
        return row.transition(s, "EXTERNAL", pendingWrites).thenCompose(active -> {
            if (!active) throw new IllegalStateException("Missing charge intent " + row.key());
            return work.apply(session -> {});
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

    private static CompletableFuture<Integer> confirmBank(boolean treasury, TransferResult.Committed paid) {
        if (!treasury) return CompletableFuture.completedFuture(0);
        var bank = AetherServiceHub.find(IslandBankService.class);
        if (bank == null) throw new SkyProblem("errors.economy");
        return bank.confirmExpense(paid);
    }

    private <T> CompletableFuture<T> refund(SkySchema s, EconomyLedgerService ledger, ChargeIntent row,
                                              Receipt receipt, Throwable failure) {
        return row.transition(s, "REFUND", pendingWrites).thenCompose(pending -> pending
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
            if (result instanceof TransferResult.Rejected denied) throw new SkyProblem("errors.charge", denied.error().message());
            if (receipt.islandRefundMinor() > 0L) {
                var bank = AetherServiceHub.find(IslandBankService.class);
                if (bank == null) throw new SkyProblem("errors.economy");
                var refunds = new java.util.ArrayList<CompletableFuture<Integer>>();
                for (var leg : transfer.legs()) {
                    if (leg.account().type() == AccountId.Type.ISLAND) {
                        refunds.add(bank.expenseRefunded(receipt.chargeId(), UUID.fromString(leg.account().ownerKey()),
                                receipt.actor(), leg.deltaMinor()));
                    }
                }
                return CompletableFuture.allOf(refunds.toArray(CompletableFuture[]::new));
            }
            return CompletableFuture.completedFuture(null);
        }).thenCompose(v -> s.db.writeVoidAsync(session -> session.update(
                "DELETE FROM " + s.pendingRefunds + " WHERE tx_id=?", p -> p.setString(1, transfer.note()))));
    }

    public void retryPendingRefunds() {
        SkySchema s = schema;
        if (s == null) return;
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (ledger == null) return;
        if (recovering.busy(s)) return;
        recovering.run(s, () -> retry(s, ledger, "")).whenComplete((v, failure) -> {
            if (failure != null) plugin.getSLF4JLogger().error("Refund recovery failed", failure);
        });
    }

    private CompletableFuture<Void> retry(SkySchema s, EconomyLedgerService ledger, String after) {
        return s.db.readAsync(session -> ChargeIntent.pending(session, s, after)).thenCompose(rows -> {
            if (rows.isEmpty()) return CompletableFuture.completedFuture(null);
            var flushed = after.isEmpty() ? ledger.flush() : CompletableFuture.completedFuture(null);
            return flushed.thenCompose(v -> BackgroundIoExecutor.forEachAsync(rows, 16, row -> retryCharge(s, ledger, row)))
                    .thenCompose(v -> rows.size() < ChargeIntent.PAGE ? CompletableFuture.completedFuture(null)
                            : retry(s, ledger, rows.getLast().key()));
        });
    }

    private CompletableFuture<Void> retryCharge(SkySchema s, EconomyLedgerService ledger, ChargeIntent row) {
        return CompletableFuture.completedFuture(row).thenCompose(r -> ledger.durableReceipt(r.chargeId()))
                .thenCompose(paid -> {
                    if (paid == null) return row.discardUnconfirmed(s);
                    var spec = ledger.currencies().require(CurrencyId.of(row.currencyCode()));
                    return settle(s, ledger, row.recover(paid, spec.rules().maxBalanceMinor()));
                }).exceptionallyCompose(ex -> {
                    plugin.getSLF4JLogger().error("Refund {} still pending", row.key(), ex);
                    return recordRefundFailure(s, row.key(), ex.toString());
                });
    }

    private CompletableFuture<Void> recordRefundFailure(SkySchema s, String txId, String error) {
        return s.db.writeVoidAsync(session -> session.update(
                "UPDATE " + s.pendingRefunds + " SET attempts=attempts+1,last_error=? WHERE tx_id=?",
                p -> p.setString(1, error).setString(2, txId))).exceptionally(ex -> {
            plugin.getSLF4JLogger().error("Failed to update refund attempt {}", txId, ex);
            return null;
        });
    }
}
