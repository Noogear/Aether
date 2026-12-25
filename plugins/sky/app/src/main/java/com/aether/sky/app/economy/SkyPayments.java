package com.aether.sky.app.economy;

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
import com.aether.sky.app.AetherSkyPlugin;
import com.aether.sky.app.storage.SkySchema;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;

/** Charges routed accounts, reverses exact legs on failure, formats currency, and aggregates modifiers. */
public final class SkyPayments implements IslandModifierService {
    private record Receipt(LedgerTransfer reversal, LocalDate dayUtc, UUID actor, long islandRefundMinor) {}

    private final AetherSkyPlugin plugin;
    private final BackgroundIoExecutor lane;
    private final Supplier<CurrencyId> currencySupplier;
    private final AetherRegistry<Provider> modifiers = AetherRegistry.create("sky_modifiers");
    private volatile @Nullable SkySchema schema;

    public SkyPayments(AetherSkyPlugin plugin, Supplier<CurrencyId> currencySupplier) {
        this.plugin = plugin;
        this.currencySupplier = currencySupplier;
        lane = plugin.io(BackgroundIoExecutor.IoDomain.DATABASE);
    }

    public void attachSchema(SkySchema schema) { this.schema = schema; }

    public CurrencyId currency() { return currencySupplier.get(); }

    public String format(long minor) { return format(minor, null); }

    public String format(long minor, @Nullable CurrencyId override) {
        CurrencyId cur = override != null ? override : currency();
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        CurrencySpec spec = ledger == null ? null : ledger.currencies().find(cur);
        return spec != null ? spec.format(minor) : MoneyMath128.formatMinor(minor, 2);
    }

    public String formatPlain(long minor, @Nullable CurrencyId override) {
        CurrencyId cur = override != null ? override : currency();
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        CurrencySpec spec = ledger == null ? null : ledger.currencies().find(cur);
        return MoneyMath128.formatMinor(minor, spec != null ? spec.scale() : 2);
    }

    public long parse(String input) { return parse(input, null); }

    public long parse(String input, @Nullable CurrencyId override) {
        CurrencyId cur = override != null ? override : currency();
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        CurrencySpec spec = ledger == null ? null : ledger.currencies().find(cur);
        if (ledger == null || spec == null) throw new SkyProblem("errors.economy");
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

    public <T> CompletableFuture<T> spend(
            UUID payer, @Nullable Island island, long amount, String reason, Supplier<CompletableFuture<T>> work
    ) {
        return spend(payer, island, amount, null, reason, work);
    }

    public <T> CompletableFuture<T> spend(
            UUID payer, @Nullable Island island, long amount, @Nullable CurrencyId override,
            String reason, Supplier<CompletableFuture<T>> work
    ) {
        if (amount < 0L) throw new IllegalArgumentException("Negative cost");
        boolean hasListeners = SkyEvents.Operation.getHandlerList().getRegisteredListeners().length > 0;
        if (!hasListeners && amount == 0L) return invokeWork(work);
        UUID tx = UUID.randomUUID();
        CurrencyId cur = override != null ? override : currency();
        CompletableFuture<UUID> gate = hasListeners
                ? plugin.scheduler().supplyGlobal(() -> {
                    SkyEvents.Operation event = new SkyEvents.Operation(tx.toString(), payer, island, cur, amount, reason);
                    if (!event.callEvent()) {
                        String msg = event.cancelReason();
                        throw msg == null || msg.isBlank() ? new SkyProblem("errors.cancelled") : new SkyProblem(msg);
                    }
                    return tx;
                })
                : CompletableFuture.completedFuture(tx);
        return gate.thenComposeAsync(id -> {
            if (amount == 0L) return invokeWork(work);
            if (schema == null) return CompletableFuture.failedFuture(new IllegalStateException("SkyPayments schema not attached"));
            UUID islandId = island == null ? null : island.id();
            return lane.supply(() -> charge(id, payer, islandId, cur, amount, reason))
                    .thenCompose(receipt -> invokeWork(work).exceptionallyCompose(failure -> refund(receipt, failure)));
        }, lane);
    }

    private static <T> CompletableFuture<T> invokeWork(Supplier<CompletableFuture<T>> work) {
        try {
            return work.get();
        } catch (RuntimeException ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }

    private Receipt charge(UUID id, UUID payer, @Nullable UUID island, CurrencyId cur, long amount, String reason) {
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (ledger == null) throw new SkyProblem("errors.economy");
        var context = new LedgerRoutingPolicy.Context(id, TxChannel.ISLAND_BANK, "AetherSky", reason);
        var request = new LedgerRoutingPolicy.RoutingRequest(context, payer, payer, island, cur, amount);
        LocalDate day = LocalDate.now(ZoneOffset.UTC);
        var result = ledger.routeExpense(request);
        if (result instanceof TransferResult.Rejected rejected) throw new SkyProblem("errors.charge", rejected.error());
        var paid = (TransferResult.Committed) result;
        List<LedgerTransfer.Leg> reversalLegs = new ArrayList<>();
        long maxBal = ledger.currencies().require(cur).rules().maxBalanceMinor();
        long islandAmount = 0L;
        long totalRefund = 0L;
        if (!paid.deltas().isEmpty()) {
            for (var entry : paid.deltas().entrySet()) {
                AccountId acct = entry.getKey();
                long delta = entry.getValue();
                if (delta >= 0L || acct.isSystem()) continue;
                long back = Math.negateExact(delta);
                if (acct.type() == AccountId.Type.ISLAND) islandAmount += back;
                reversalLegs.add(new LedgerTransfer.Leg(acct, cur, back, true, maxBal));
                totalRefund = Math.addExact(totalRefund, back);
            }
        }
        if (totalRefund != amount) {
            throw new IllegalStateException("Committed charge debit sum " + totalRefund + " != " + amount + " for tx " + id);
        }
        reversalLegs.add(new LedgerTransfer.Leg(AccountId.SYSTEM_SINK, cur, -totalRefund, false, Long.MAX_VALUE));
        UUID refundId = UUID.nameUUIDFromBytes(("sky-refund/" + id).getBytes(StandardCharsets.UTF_8));
        var transfer = new LedgerTransfer(refundId, TxChannel.ISLAND_BANK, "AetherSky", payer, reversalLegs, "refund/" + id);
        return new Receipt(transfer, day, payer, islandAmount);
    }

    private <T> CompletableFuture<T> refund(Receipt receipt, Throwable failure) {
        var transfer = receipt.reversal();
        return lane.<T>supply(() -> {
            var ledger = AetherServiceHub.find(EconomyLedgerService.class);
            TransferResult result = ledger == null ? null : ledger.executeAtomic(transfer);
            if (!(result instanceof TransferResult.Committed paid)) {
                plugin.getSLF4JLogger().error("Refund {} queued for retry: {}", transfer, result, failure);
                persistPendingRefund(receipt, result == null ? "economy_unavailable" : result.toString());
                var error = new SkyProblem("errors.refund", transfer.txId());
                error.initCause(failure);
                throw error;
            }
            notifyBankRefund(paid, transfer, receipt);
            throw new CompletionException(failure);
        });
    }

    private void notifyBankRefund(TransferResult.Committed paid, LedgerTransfer transfer, Receipt receipt) {
        var bank = AetherServiceHub.find(IslandBankService.class);
        if (bank == null || paid.idempotentReplay() || receipt.islandRefundMinor() <= 0L) return;
        for (var leg : transfer.legs()) {
            if (leg.account().type() == AccountId.Type.ISLAND) {
                bank.expenseRefunded(UUID.fromString(leg.account().ownerKey()),
                        receipt.actor(), leg.deltaMinor(), receipt.dayUtc());
            }
        }
    }

    private void persistPendingRefund(Receipt receipt, String error) {
        SkySchema s = schema;
        LedgerTransfer tx = receipt.reversal();
        if (s == null) {
            plugin.getSLF4JLogger().error("Schema not attached during refund persistence; tx={}, legs={}", tx.txId(), tx.legs());
            throw new IllegalStateException("Schema not attached during refund persistence");
        }
        String legsSpec = encodeLegs(tx.legs());
        String curCode = tx.legs().getFirst().currency().code();
        s.db.writeVoidAsync(session -> session.update(
                "INSERT INTO " + s.pendingRefunds + "(tx_id,refund_id,actor_uuid,currency_code,legs_spec,day_utc,attempts,last_error,created_at)"
                        + " VALUES(?,?,?,?,?,?,1,?,?)",
                p -> p.setString(1, tx.note()).setString(2, tx.txId().toString())
                        .setString(3, receipt.actor().toString()).setString(4, curCode).setString(5, legsSpec)
                        .setString(6, receipt.dayUtc().toString()).setString(7, error)
                        .setLong(8, System.currentTimeMillis()))).exceptionally(ex -> {
            plugin.getSLF4JLogger().error("Failed to persist pending refund {}", tx.txId(), ex);
            return null;
        });
    }

    public void retryPendingRefunds() {
        SkySchema s = schema;
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (s == null || ledger == null) return;
        var rows = s.db.read(session -> session.queryList(
                "SELECT tx_id,refund_id,actor_uuid,currency_code,legs_spec,day_utc FROM " + s.pendingRefunds + " WHERE attempts < 20",
                com.aether.core.db.SqlSession.ParamBinder.NONE,
                r -> new String[]{r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6)}));
        for (String[] row : rows) {
            try {
                retryOne(s, ledger, row);
            } catch (IllegalStateException | IllegalArgumentException ex) {
                plugin.getSLF4JLogger().error("Corrupt pending refund row {}: {}", row[0], ex.getMessage(), ex);
                recordRefundFailure(s, row[0], "corrupt_row: " + ex.getMessage());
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

    private void retryOne(SkySchema s, EconomyLedgerService ledger, String[] row) {
        CurrencyId cur = CurrencyId.of(row[3]);
        CurrencySpec spec = ledger.currencies().find(cur);
        if (spec == null) {
            plugin.getSLF4JLogger().error("Pending refund {} references unknown currency {}", row[0], cur.code());
            recordRefundFailure(s, row[0], "unknown_currency");
            return;
        }
        List<LedgerTransfer.Leg> legs = decodeLegs(row[4], cur, spec.rules().maxBalanceMinor());
        UUID refundId = UUID.fromString(row[1]);
        UUID actor = UUID.fromString(row[2]);
        var transfer = new LedgerTransfer(refundId, TxChannel.ISLAND_BANK, "AetherSky", actor, legs, row[0]);
        var res = ledger.executeAtomic(transfer);
        if (res instanceof TransferResult.Committed paid) {
            long islandSum = legs.stream().filter(l -> l.account().type() == AccountId.Type.ISLAND)
                    .mapToLong(LedgerTransfer.Leg::deltaMinor).sum();
            notifyBankRefund(paid, transfer, new Receipt(transfer, LocalDate.parse(row[5]), actor, islandSum));
            s.db.writeVoidAsync(session -> session.update("DELETE FROM " + s.pendingRefunds + " WHERE tx_id=?",
                    p -> p.setString(1, row[0]))).exceptionally(ex -> {
                plugin.getSLF4JLogger().error("Failed to remove settled refund {}", row[0], ex);
                return null;
            });
        } else {
            recordRefundFailure(s, row[0], res.toString());
        }
    }

    private static String encodeLegs(List<LedgerTransfer.Leg> legs) {
        StringBuilder sb = new StringBuilder();
        for (var leg : legs) {
            if (!sb.isEmpty()) sb.append(';');
            sb.append(leg.account().type().name()).append(':').append(leg.account().ownerKey()).append(':').append(leg.deltaMinor());
        }
        return sb.toString();
    }

    private static List<LedgerTransfer.Leg> decodeLegs(String encoded, CurrencyId cur, long maxBal) {
        if (encoded.isEmpty()) {
            throw new IllegalStateException("Empty pending refund legs");
        }
        List<LedgerTransfer.Leg> legs = new ArrayList<>();
        for (String part : encoded.split(";")) {
            String[] f = part.split(":", 3);
            if (f.length != 3) {
                throw new IllegalStateException("Corrupt pending refund leg: " + part);
            }
            AccountId.Type type = AccountId.Type.valueOf(f[0]);
            AccountId acct = new AccountId(type, f[1]);
            long delta = Long.parseLong(f[2]);
            long cap = acct.isSystem() ? Long.MAX_VALUE : maxBal;
            legs.add(new LedgerTransfer.Leg(acct, cur, delta, !acct.isSystem(), cap));
        }
        return legs;
    }
}
