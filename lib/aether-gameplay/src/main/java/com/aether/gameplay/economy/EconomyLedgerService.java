package com.aether.gameplay.economy;

import com.aether.core.kernel.ResourceScope.Registration;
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

    /** Reads minor units. A cold account may require database I/O. */
    long balanceMinor(AccountId account, CurrencyId currency);

    /** Shares an account load with synchronous ledger operations and completes inline on cache hits. */
    CompletableFuture<Long> balanceAsync(AccountId account, CurrencyId currency);

    /** Returns a cached balance or schedules warming and returns null. Never reads storage on the caller. */
    @Nullable Long balanceIfReady(AccountId account, CurrencyId currency);

    /** Resolves a cached name and schedules lookup on a miss. */
    @Nullable UUID playerIfReady(String name);

    /** Issues one new ledger-owned ID and tries the transfer without waiting for locks or storage. */
    TransferResult tryNewTransfer(java.util.function.Function<UUID, LedgerTransfer> factory);

    /** Executes a multi-leg transfer atomically in memory and enqueues durable write-behind WAL persistence. */
    TransferResult executeAtomic(LedgerTransfer transfer);

    /** Executes atomically and completes after the durable database commit flushes. */
    CompletableFuture<TransferResult> submit(LedgerTransfer transfer);

    /** Waits for the write associated with this ledger's receipt, independent of later batches. */
    CompletableFuture<Void> confirm(TransferResult.Committed receipt);

    /** Resolves once all prior writes have been acknowledged by storage. */
    CompletableFuture<Integer> flush();

    /** Returns the original postings only once the transaction is durable. */
    CompletableFuture<TransferResult.@Nullable Committed> durableReceipt(UUID txId);

    /** Retains a failed idempotent routing notification for retry by transaction id. */
    void retryNotification(UUID txId, Runnable notification);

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

    @Nullable UUID findPlayerByName(String playerName);

    /** Registers one routing policy until its owner releases the binding. */
    Registration registerRoutingPolicy(LedgerRoutingPolicy policy);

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
        LedgerRoutingPolicy.Context ctx = request.context();
        CurrencySpec spec = currencies().find(request.currency());
        if (spec == null) {
            return new TransferResult.Rejected(ctx.txId(), EconomyError.UNKNOWN_CURRENCY, "Unknown currency: " + request.currency().code());
        }
        if (policy != null) {
            var plan = income ? policy.planIncome(request, this) : policy.planExpense(request, this);
            if (plan instanceof LedgerRoutingPolicy.Decision.Deny deny) {
                return new TransferResult.Rejected(ctx.txId(), deny.error(), deny.detail());
            }
            if (plan instanceof LedgerRoutingPolicy.Decision.Allow allow) return executeRouted(request, income, allow);
        }
        AccountId account = AccountId.player(request.ownerId());
        LedgerTransfer tx = income
                ? LedgerTransfer.mint(ctx.txId(), ctx.channel(), ctx.sourcePlugin(), request.actorId(), account, spec, request.amountMinor(), ctx.note())
                : LedgerTransfer.burn(ctx.txId(), ctx.channel(), ctx.sourcePlugin(), request.actorId(), account, spec, request.amountMinor(), ctx.note());
        return executeAtomic(tx);
    }

    private TransferResult executeRouted(LedgerRoutingPolicy.RoutingRequest request, boolean income,
                                         LedgerRoutingPolicy.Decision.Allow allow) {
        var ctx = request.context();
        boolean committed = false;
        try {
            if (!balanced(request, income, allow)) {
                return new TransferResult.Rejected(ctx.txId(), EconomyError.ROUTING_REJECTED, "Inconsistent routed postings");
            }
            var result = executeAtomic(new LedgerTransfer(ctx.txId(), ctx.channel(), ctx.sourcePlugin(),
                    request.actorId(), allow.legs(), ctx.note()));
            committed = result instanceof TransferResult.Committed c && !c.idempotentReplay();
            return result;
        } finally {
            notifyRoute(ctx.txId(), committed ? allow.onCommitted() : allow.onRejected());
        }
    }

    private static boolean balanced(LedgerRoutingPolicy.RoutingRequest request, boolean income,
                                    LedgerRoutingPolicy.Decision.Allow allow) {
        long source = request.amountMinor(), destination = source;
        for (var leg : allow.legs()) {
            if (!validPosting(request, income, leg)) return false;
            if (leg.deltaMinor() < 0) {
                if (leg.deltaMinor() < -source) return false;
                source += leg.deltaMinor();
            } else {
                if (leg.deltaMinor() > destination) return false;
                destination -= leg.deltaMinor();
            }
        }
        return source == 0 && destination == 0;
    }

    private static boolean validPosting(LedgerRoutingPolicy.RoutingRequest request, boolean income, LedgerTransfer.Leg leg) {
        if (!request.currency().equals(leg.currency()) || leg.deltaMinor() == 0) return false;
        AccountId account = leg.account();
        if (income) return (leg.deltaMinor() < 0) == AccountId.SYSTEM_FAUCET.equals(account);
        if (leg.deltaMinor() > 0) return AccountId.SYSTEM_SINK.equals(account);
        if (!leg.requireNonNegative()) return false;
        return switch (account.type()) {
            case PLAYER -> account.equals(AccountId.player(request.ownerId()));
            case ISLAND -> request.islandId() != null && account.equals(AccountId.island(request.islandId()));
            case SYSTEM -> false;
        };
    }

    private void notifyRoute(UUID tx, @Nullable Runnable action) {
        if (action == null) return;
        try {
            action.run();
        } catch (RuntimeException ex) {
            LoggerFactory.getLogger(EconomyLedgerService.class).error("Routing notification failed for {}", tx, ex);
            retryNotification(tx, action);
        }
    }
}
