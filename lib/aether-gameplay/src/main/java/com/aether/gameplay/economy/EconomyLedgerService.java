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
    void setRoutingPolicy(@Nullable LedgerRoutingPolicy policy);

    @Nullable LedgerRoutingPolicy routingPolicy();

    /** Routes an income payout through the active {@link LedgerRoutingPolicy} or directly mints to the player. */
    default TransferResult routeIncome(LedgerRoutingPolicy.RoutingRequest request) {
        return route(request, true);
    }

    /** Routes an expense charge through the active {@link LedgerRoutingPolicy} or directly burns from the player. */
    default TransferResult routeExpense(LedgerRoutingPolicy.RoutingRequest request) {
        return route(request, false);
    }

    private TransferResult route(LedgerRoutingPolicy.RoutingRequest request, boolean income) {
        LedgerRoutingPolicy policy = routingPolicy();
        if (policy != null) {
            return executeRouted(request, income ? policy.planIncome(request, this) : policy.planExpense(request, this));
        }
        LedgerRoutingPolicy.Context ctx = request.context();
        CurrencySpec spec = currencies().find(request.currency());
        if (spec == null) {
            return new TransferResult.Rejected(ctx.txId(), EconomyError.UNKNOWN_CURRENCY, "Unknown currency: " + request.currency().code());
        }
        AccountId account = AccountId.player(request.ownerId());
        LedgerTransfer tx = income
                ? LedgerTransfer.mint(ctx.txId(), ctx.channel(), ctx.sourcePlugin(), request.actorId(), account, spec, request.amountMinor(), ctx.note())
                : LedgerTransfer.burn(ctx.txId(), ctx.channel(), ctx.sourcePlugin(), request.actorId(), account, spec, request.amountMinor(), ctx.note());
        return executeAtomic(tx);
    }

    private TransferResult executeRouted(LedgerRoutingPolicy.RoutingRequest request, LedgerRoutingPolicy.Decision decision) {
        LedgerRoutingPolicy.Context ctx = request.context();
        return switch (decision) {
            case LedgerRoutingPolicy.Decision.Deny deny -> new TransferResult.Rejected(ctx.txId(), deny.error(), deny.detail());
            case LedgerRoutingPolicy.Decision.Allow allow -> {
                TransferResult result;
                try {
                    result = executeAtomic(new LedgerTransfer(ctx.txId(), ctx.channel(), ctx.sourcePlugin(),
                            request.actorId(), allow.legs(), ctx.note()));
                } catch (RuntimeException | Error ex) {
                    if (allow.onRejected() != null) {
                        try {
                            allow.onRejected().run();
                        } catch (Throwable rejectEx) {
                            if (rejectEx instanceof Error err) {
                                err.addSuppressed(ex);
                                throw err;
                            }
                            ex.addSuppressed(rejectEx);
                        }
                    }
                    throw ex;
                }
                if (result instanceof TransferResult.Committed c && !c.idempotentReplay()) {
                    Runnable onCommitted = allow.onCommitted();
                    if (onCommitted != null) {
                        try {
                            onCommitted.run();
                        } catch (RuntimeException callbackEx) {
                            LoggerFactory.getLogger(EconomyLedgerService.class)
                                    .error("Post-commit routing hook failed for tx {}", ctx.txId(), callbackEx);
                            throw callbackEx;
                        }
                    }
                } else if (allow.onRejected() != null) {
                    allow.onRejected().run();
                }
                yield result;
            }
        };
    }
}
