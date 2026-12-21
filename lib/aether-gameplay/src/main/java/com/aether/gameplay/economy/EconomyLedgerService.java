package com.aether.gameplay.economy;

import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Core multi-currency ACID ledger SPI registered in {@code AetherServiceHub} by {@code AetherEconomy}.
 * All other Aether plugins depend only on this SPI rather than Vault or database internals.
 */
public interface EconomyLedgerService {

    CurrencyRegistry currencies();

    /** O(1) memory-cached balance lookup in minor currency units. */
    long balanceMinor(AccountId account, CurrencyId currency);

    /** Executes a multi-leg transfer atomically in memory and enqueues durable write-behind WAL persistence. */
    TransferResult executeAtomic(LedgerTransfer transfer);

    /** Executes atomically and completes after the durable database commit flushes. */
    CompletableFuture<TransferResult> submit(LedgerTransfer transfer);

    /** Atomically sets a player/island account balance to {@code targetMinor} via an ADMIN adjustment transfer. */
    TransferResult setBalance(
            UUID txId,
            String sourcePlugin,
            @Nullable UUID actorId,
            AccountId account,
            CurrencyId currency,
            long targetMinor,
            String note
    );

    boolean isPayBlocked(UUID playerId);

    boolean togglePayBlocked(UUID playerId, String playerName);

    void recordPlayerName(UUID playerId, String playerName);

    @Nullable UUID findPlayerByName(String playerName);

    /** Registers or clears an optional routing policy (e.g., {@code AetherSky} island treasury routing). */
    default void setRoutingPolicy(@Nullable LedgerRoutingPolicy policy) {}

    default @Nullable LedgerRoutingPolicy routingPolicy() {
        return null;
    }

    /** Routes an income payout through the active {@link LedgerRoutingPolicy} or directly mints to the player. */
    default TransferResult routeIncome(LedgerRoutingPolicy.RoutingRequest request) {
        LedgerRoutingPolicy policy = routingPolicy();
        if (policy != null) {
            return executeRouted(request, policy.planIncome(request, this));
        }
        CurrencySpec spec = currencies().find(request.currency()).orElse(null);
        if (spec == null) {
            return new TransferResult.Rejected(request.txId(), EconomyError.UNKNOWN_CURRENCY, "Unknown currency: " + request.currency().code());
        }
        return executeAtomic(LedgerTransfer.mint(
                request.txId(), request.channel(), request.sourcePlugin(),
                request.actorId(), AccountId.player(request.ownerId()), spec, request.amountMinor(), request.note()
        ));
    }

    /** Routes an expense charge through the active {@link LedgerRoutingPolicy} or directly burns from the player. */
    default TransferResult routeExpense(LedgerRoutingPolicy.RoutingRequest request) {
        LedgerRoutingPolicy policy = routingPolicy();
        if (policy != null) {
            return executeRouted(request, policy.planExpense(request, this));
        }
        CurrencySpec spec = currencies().find(request.currency()).orElse(null);
        if (spec == null) {
            return new TransferResult.Rejected(request.txId(), EconomyError.UNKNOWN_CURRENCY, "Unknown currency: " + request.currency().code());
        }
        return executeAtomic(LedgerTransfer.burn(
                request.txId(), request.channel(), request.sourcePlugin(),
                request.actorId(), AccountId.player(request.ownerId()), spec, request.amountMinor(), request.note()
        ));
    }

    private TransferResult executeRouted(LedgerRoutingPolicy.RoutingRequest request, LedgerRoutingPolicy.Decision decision) {
        return switch (decision) {
            case LedgerRoutingPolicy.Decision.Deny deny -> new TransferResult.Rejected(request.txId(), deny.error(), deny.detail());
            case LedgerRoutingPolicy.Decision.Allow allow -> {
                TransferResult result = executeAtomic(new LedgerTransfer(
                        request.txId(), request.channel(), request.sourcePlugin(),
                        request.actorId() != null ? request.actorId() : request.ownerId(),
                        allow.legs(), request.note()
                ));
                if (result.isCommitted() && allow.onCommitted() != null) {
                    try {
                        allow.onCommitted().run();
                    } catch (Throwable callbackEx) {
                        LoggerFactory.getLogger(EconomyLedgerService.class)
                                .error("Post-commit routing hook failed for tx {}", request.txId(), callbackEx);
                        if (callbackEx instanceof Error err) throw err;
                    }
                }
                yield result;
            }
        };
    }
}
