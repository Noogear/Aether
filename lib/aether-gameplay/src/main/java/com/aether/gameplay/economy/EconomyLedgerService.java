package com.aether.gameplay.economy;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.gameplay.economy.LedgerRoutingPolicy.CompositeRoutingRequest;
import com.aether.gameplay.economy.LedgerRoutingPolicy.Decision;
import com.aether.gameplay.economy.LedgerRoutingPolicy.RoutingRequest;
import org.jspecify.annotations.Nullable;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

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

    private TransferResult route(RoutingRequest request, boolean income) {
        var order = new CompositeRoutingRequest(request.context(), request.ownerId(), request.actorId(),
                request.islandId(), java.util.Map.of(request.currency(), request.amountMinor()));
        return route(order, income, null, routingPolicy());
    }

    /** 规划所有币种后、账本执行前同步持久化调用方意图。调用方须在数据库工作线程执行。 */
    default TransferResult routeCompositeExpense(CompositeRoutingRequest order, Consumer<LedgerTransfer> beforePost) {
        return route(order, false, beforePost, routingPolicy());
    }

    default TransferResult routeCompositeExpense(CompositeRoutingRequest order) {
        return route(order, false, null, routingPolicy());
    }

    /** 多币收入与支出共用预留和通知边界。 */
    default TransferResult routeCompositeIncome(CompositeRoutingRequest order, Consumer<LedgerTransfer> beforePost) {
        return route(order, true, beforePost, routingPolicy());
    }

    /** 显式选择仅用钱包的交易，不调用外部路由策略。 */
    default TransferResult walletExpense(CompositeRoutingRequest order, Consumer<LedgerTransfer> beforePost) {
        return route(order, false, beforePost, null);
    }

    private TransferResult route(CompositeRoutingRequest order, boolean income,
                                 @Nullable Consumer<LedgerTransfer> beforePost, @Nullable LedgerRoutingPolicy policy) {
        var ctx = order.context();
        var legs = new ArrayList<LedgerTransfer.Leg>();
        var permits = new ArrayList<Decision.Allow>();
        boolean committed = false;
        try {
            for (var entry : order.amounts().entrySet()) {
                var request = new RoutingRequest(ctx, order.ownerId(), order.actorId(), order.islandId(),
                        entry.getKey(), entry.getValue());
                var spec = currencies().find(request.currency());
                if (spec == null) {
                    return new TransferResult.Rejected(ctx.txId(), EconomyError.UNKNOWN_CURRENCY, request.currency().code());
                }
                Decision plan = policy == null ? Decision.Direct.INSTANCE
                        : income ? policy.planIncome(request, this) : policy.planExpense(request, this);
                if (plan instanceof Decision.Deny deny) {
                    return new TransferResult.Rejected(ctx.txId(), deny.error(), deny.detail());
                }
                if (plan instanceof Decision.Allow allow) {
                    permits.add(allow);
                    if (!balanced(request, income, allow)) {
                        return new TransferResult.Rejected(ctx.txId(), EconomyError.ROUTING_REJECTED, "Inconsistent postings");
                    }
                    legs.addAll(allow.legs());
                } else {
                    legs.addAll(direct(request, spec, income).legs());
                }
            }
            var transfer = new LedgerTransfer(ctx.txId(), ctx.channel(), ctx.sourcePlugin(), order.actorId(), legs, ctx.note());
            if (beforePost != null) beforePost.accept(transfer);
            var result = executeAtomic(transfer);
            committed = result instanceof TransferResult.Committed c && !c.idempotentReplay();
            return result;
        } finally {
            finishRoutes(ctx.txId(), permits, committed);
        }
    }

    private static LedgerTransfer direct(RoutingRequest request, CurrencySpec spec, boolean income) {
        var ctx = request.context();
        var account = AccountId.player(request.ownerId());
        return income
                ? LedgerTransfer.mint(ctx.txId(), ctx.channel(), ctx.sourcePlugin(), request.actorId(), account, spec, request.amountMinor(), ctx.note())
                : LedgerTransfer.burn(ctx.txId(), ctx.channel(), ctx.sourcePlugin(), request.actorId(), account, spec, request.amountMinor(), ctx.note());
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
        if (income) {
            if (leg.deltaMinor() < 0) return AccountId.SYSTEM_FAUCET.equals(account);
            return account.type() == AccountId.Type.PLAYER || (request.islandId() != null
                    && account.equals(AccountId.island(request.islandId())));
        }
        if (leg.deltaMinor() > 0) return AccountId.SYSTEM_SINK.equals(account);
        if (!leg.requireNonNegative()) return false;
        return switch (account.type()) {
            case PLAYER -> account.equals(AccountId.player(request.ownerId()));
            case ISLAND -> request.islandId() != null && account.equals(AccountId.island(request.islandId()));
            case SYSTEM -> false;
        };
    }

    private void finishRoutes(UUID tx, List<Decision.Allow> permits, boolean committed) {
        // 账本的重试队列按交易号去重，失败的多条通知必须合并提交。
        if (permits.isEmpty()) return;
        List<Runnable> failures = new ArrayList<>();
        for (var permit : committed ? permits : permits.reversed()) {
            var action = committed ? permit.onCommitted() : permit.onRejected();
            if (action == null) continue;
            try {
                action.run();
            } catch (RuntimeException ex) {
                LoggerFactory.getLogger(EconomyLedgerService.class).error("Routing notification failed for {}", tx, ex);
                failures.add(action);
            }
        }
        if (!failures.isEmpty()) retryNotification(tx, () -> failures.forEach(Runnable::run));
    }
}
