package com.aether.sky.app.economy;

import com.aether.sky.app.AetherSkyPlugin;
import com.aether.sky.api.SkyProblem;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.aether.sky.api.SkyOperationEvent;
import com.aether.sky.api.IslandBankService;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Charges the selected account and refunds a failed island operation. */
public final class SkyPayments {
    private final AetherSkyPlugin plugin;
    private final BackgroundIoExecutor lane;

    public SkyPayments(AetherSkyPlugin plugin) {
        this.plugin = plugin;
        lane = plugin.io(BackgroundIoExecutor.IoDomain.DATABASE);
    }

    public <T> CompletableFuture<T> spend(UUID payer, @Nullable UUID island, long amount, String reason,
                                   Supplier<CompletableFuture<T>> work) {
        if (amount < 0) throw new IllegalArgumentException("Negative cost");
        UUID tx = UUID.randomUUID();
        return plugin.scheduler().supplyGlobal(() -> {
            if (!new SkyOperationEvent(tx, payer, island, amount, reason).callEvent()) throw new SkyProblem("errors.cancelled");
            return tx;
        }).thenCompose(id -> {
            if (amount == 0) return work.get();
            return lane.supply(() -> charge(id, payer, island, amount, reason)).thenCompose(receipt ->
                    CompletableFuture.completedFuture(receipt).thenCompose(r -> work.get())
                            .exceptionallyCompose(failure -> refund(receipt, failure)));
        });
    }

    private record Receipt(LedgerTransfer reversal, long dayUtc) {}

    private Receipt charge(UUID id, UUID payer, @Nullable UUID island, long amount, String reason) {
        var ledger = AetherServiceHub.find(EconomyLedgerService.class);
        if (ledger == null) throw new SkyProblem("errors.economy");
        var context = new LedgerRoutingPolicy.Context(id, TxChannel.ISLAND_BANK, "AetherSky", reason);
        var request = new LedgerRoutingPolicy.RoutingRequest(context, payer, payer, island, CurrencyId.COINS, amount);
        long day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toEpochDay();
        var result = ledger.routeExpense(request);
        if (result instanceof TransferResult.Rejected rejected) throw new SkyProblem("errors.charge", rejected.error());
        var paid = (TransferResult.Committed) result;
        AccountId account = island != null && paid.postBalances().containsKey(AccountId.island(island))
                ? AccountId.island(island) : AccountId.player(payer);
        UUID refund = UUID.nameUUIDFromBytes(("sky-refund/" + id).getBytes(StandardCharsets.UTF_8));
        return new Receipt(LedgerTransfer.mint(refund, TxChannel.ISLAND_BANK, "AetherSky", payer, account,
                ledger.currencies().require(CurrencyId.COINS), amount, "refund/" + id), day);
    }

    private <T> CompletableFuture<T> refund(Receipt receipt, Throwable failure) {
        var transfer = receipt.reversal();
        return lane.<T>supply(() -> {
            var ledger = AetherServiceHub.require(EconomyLedgerService.class);
            var result = ledger.executeAtomic(transfer);
            if (!(result instanceof TransferResult.Committed paid)) {
                plugin.getSLF4JLogger().error("Refund {} requires reconciliation: {}", transfer, result, failure);
                var error = new SkyProblem("errors.refund", transfer.txId());
                error.initCause(failure);
                throw error;
            }
            var bank = AetherServiceHub.find(IslandBankService.class);
            if (bank != null && !paid.idempotentReplay() && transfer.actorId() != null) {
                for (var leg : transfer.legs()) {
                    if (leg.account().type() == AccountId.Type.ISLAND) {
                        bank.expenseRefunded(UUID.fromString(leg.account().ownerKey()), transfer.actorId(), leg.deltaMinor(), receipt.dayUtc());
                    }
                }
            }
            throw new java.util.concurrent.CompletionException(failure);
        });
    }
}
