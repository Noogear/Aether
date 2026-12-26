package com.aether.economy.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import com.aether.economy.app.LedgerPersistence.LoadedPref;
import com.aether.economy.app.LedgerPersistence.PersistOp;
import com.aether.economy.app.LedgerPersistence.TransactionWrite;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import com.aether.core.kernel.ResourceScope.Registration;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Striped-lock ACID multi-currency ledger with tiered hot/cold balance caching and
 * stripe-synchronized online/offline handoff.
 */
final class MemoryBackedLedger implements EconomyLedgerService, EconomyReportService, AutoCloseable {


    private final Supplier<CurrencyRegistry> currencySupplier;
    private final LedgerPersistence persistence;
    private final WriteBehindBatcher<PersistOp> batcher;
    private final LedgerCaches caches;
    private final BackgroundIoExecutor io;
    private final ConcurrentHashMap<UUID, Runnable> notifications = new ConcurrentHashMap<>();
    private final AccountStripes stripes = new AccountStripes();
    private final AtomicReference<@Nullable LedgerRoutingPolicy> routingPolicy = new AtomicReference<>();

    private final AtomicLong sessionSeq = new AtomicLong();
    private final ConcurrentHashMap<AccountId, Long> onlineGenerations = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<BalanceKey, Long> onlineBalances = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<BalanceKey, TransactionWrite> outstanding = new ConcurrentHashMap<>();
    private final Cache<BalanceKey, Long> coldBalances = Caffeine.newBuilder()
            .maximumSize(50_000)
            .expireAfterAccess(Duration.ofMinutes(30))
            .build();

    MemoryBackedLedger(
            Supplier<CurrencyRegistry> currencySupplier,
            DatabasePool pool,
            BackgroundIoExecutor io,
            Consumer<Throwable> errorHandler
    ) {
        this.io = io;
        this.currencySupplier = Objects.requireNonNull(currencySupplier, "currencySupplier");
        this.persistence = new LedgerPersistence(Objects.requireNonNull(pool, "pool"));
        this.batcher = new WriteBehindBatcher<>(io, 256, 32, this::persist, errorHandler);
        this.caches = new LedgerCaches(persistence, batcher);
    }

    @Override public CurrencyRegistry currencies() { return currencySupplier.get(); }
    @Override
    public Registration registerRoutingPolicy(LedgerRoutingPolicy policy) {
        if (!routingPolicy.compareAndSet(null, Objects.requireNonNull(policy))) {
            throw new IllegalStateException("An economy routing policy is already active");
        }
        return () -> routingPolicy.compareAndSet(policy, null);
    }
    @Override public @Nullable LedgerRoutingPolicy routingPolicy() { return routingPolicy.get(); }
    @Override public boolean isPayBlocked(UUID playerId) { return caches.isPayBlocked(playerId); }
    @Override public boolean togglePayBlocked(UUID playerId, String playerName) { return caches.togglePayBlocked(playerId, playerName); }
    @Override public void recordPlayerName(UUID playerId, String playerName) { caches.recordPlayerName(playerId, playerName); }
    @Override public @Nullable UUID findPlayerByName(String playerName) { return caches.findPlayerByName(playerName); }
    @Override public CompletableFuture<List<BalanceRow>> leaderboard(CurrencyId currency, int page, int pageSize) {
        validatePageArgs(page, pageSize);
        return caches.leaderboard(currency, page, pageSize);
    }
    @Override public CompletableFuture<List<LedgerRecord>> accountHistory(AccountId account, int page, int pageSize) {
        validatePageArgs(page, pageSize);
        return persistence.queryHistory(account, page, pageSize);
    }
    private static void validatePageArgs(int page, int pageSize) {
        if (page < 1) {
            throw new IllegalArgumentException("page must be >= 1: " + page);
        }
        if (pageSize < 1 || pageSize > 50) {
            throw new IllegalArgumentException("pageSize must be in [1, 50]: " + pageSize);
        }
    }
    @Override public CompletableFuture<Long> totalSupply(CurrencyId currency) { return caches.totalSupply(currency); }
    @Override public void close() {
        batcher.close();
        retryNotifications();
    }
    @Override
    public CompletableFuture<TransferResult.@Nullable Committed> durableReceipt(UUID txId) {
        return io.supply(() -> persistence.loadReceipt(txId));
    }

    @Override public void retryNotification(UUID id, Runnable action) { notifications.putIfAbsent(id, action); }
    @Override public CompletableFuture<Integer> flush() {
        return batcher.flushAsync().thenApply(count -> {
            retryNotifications();
            return count;
        });
    }

    private void retryNotifications() {
        notifications.forEach((id, action) -> {
            if (!notifications.remove(id, action)) return;
            try {
                action.run();
            } catch (RuntimeException ex) {
                retryNotification(id, action);
                org.slf4j.LoggerFactory.getLogger(getClass()).error("Routing hook retry failed {}", id, ex);
            }
        });
    }

    void flushPending() { batcher.flushNow(); }
    void flushPendingAsync() {
        batcher.flushIfPending();
        if (!notifications.isEmpty()) io.execute(this::retryNotifications);
    }
    boolean isOnlineLoaded(UUID playerId) { return onlineGenerations.containsKey(AccountId.player(playerId)); }

    void onPlayerJoin(UUID playerId, String playerName) {
        AccountId account = AccountId.player(playerId);
        long generation = sessionSeq.incrementAndGet();
        reserve(account, generation, false);
        loadSession(playerId, playerName, account, generation);
    }

    /** Reserve before submission so a quit can invalidate even a queued fallback. */
    void attachIfAbsent(UUID id, String name, java.util.concurrent.Executor lane) {
        AccountId account = AccountId.player(id);
        long generation = sessionSeq.incrementAndGet();
        if (!reserve(account, generation, true)) return;
        try {
            lane.execute(() -> {
                if (Objects.equals(onlineGenerations.get(account), generation)) loadSession(id, name, account, generation);
            });
        } catch (RuntimeException rejected) {
            release(account, generation);
            throw rejected;
        }
    }

    private boolean reserve(AccountId account, long generation, boolean onlyIfAbsent) {
        int stripe = stripes.stripeOf(account);
        stripes.lockSingle(stripe);
        try {
            if (onlyIfAbsent && onlineGenerations.containsKey(account)) return false;
            onlineGenerations.put(account, generation);
            return true;
        } finally {
            stripes.unlockSingle(stripe);
        }
    }

    private void loadSession(UUID playerId, String playerName, AccountId account, long generation) {
        try {
            loadBalances(playerId, playerName, account, generation);
        } catch (RuntimeException error) {
            release(account, generation);
            throw error;
        }
    }

    private void loadBalances(UUID playerId, String playerName, AccountId account, long generation) {
        int stripe = stripes.stripeOf(account);
        Object2LongMap<CurrencyId> loaded = persistence.loadPlayerBalances(playerId);
        LoadedPref pref = persistence.loadPlayerPref(playerId);
        stripes.lockSingle(stripe);
        try {
            Long active = onlineGenerations.get(account);
            if (active == null || active.longValue() != generation) return;
            for (CurrencySpec spec : currencies().all()) {
                BalanceKey key = new BalanceKey(account, spec.id());
                Long cold = cachedBalance(key);
                long value = cold != null ? cold : loaded.getOrDefault(spec.id(), spec.rules().defaultBalanceMinor());
                onlineBalances.putIfAbsent(key, value);
            }
        } finally {
            stripes.unlockSingle(stripe);
        }
        if (pref != null) caches.cachePref(playerId, pref.payBlocked());
        caches.recordPlayerName(playerId, playerName);
    }

    /** Atomically demotes a quitting player from the hot map back to bounded cold LRU under the account stripe lock. */
    void onPlayerQuit(UUID playerId) {
        release(AccountId.player(playerId), null);
    }

    private void release(AccountId account, @Nullable Long generation) {
        int stripe = stripes.stripeOf(account);
        stripes.lockSingle(stripe);
        try {
            if (generation != null && !generation.equals(onlineGenerations.get(account))) return;
            onlineGenerations.remove(account);
            for (CurrencySpec spec : currencies().all()) {
                BalanceKey key = new BalanceKey(account, spec.id());
                Long value = onlineBalances.remove(key);
                if (value != null) coldBalances.put(key, value);
            }
        } finally {
            stripes.unlockSingle(stripe);
        }
    }

    @Override
    public long balanceMinor(AccountId account, CurrencyId currency) {
        currencies().require(currency);
        BalanceKey key = new BalanceKey(account, currency);
        Long hot = onlineBalances.get(key);
        if (hot != null) return hot;
        Long cold = cachedBalance(key);
        return cold == null ? coldBalances.get(key, this::loadBalance) : cold;
    }

    private @Nullable Long cachedBalance(BalanceKey key) {
        Long cold = coldBalances.getIfPresent(key);
        if (cold != null) return cold;
        var write = outstanding.get(key);
        return write == null ? null : write.staged().getLong(key);
    }

    private long loadBalance(BalanceKey key) {
        Long value = persistence.loadAccountBalance(key.account(), key.currency());
        if (value != null) return value;
        CurrencySpec spec = currencies().require(key.currency());
        return key.account().type() == AccountId.Type.PLAYER ? spec.rules().defaultBalanceMinor() : 0L;
    }

    @Override
    public TransferResult executeAtomic(LedgerTransfer transfer) {
        int[] lockOrder = stripes.orderFor(transfer.txId(), transfer.legs());
        stripes.lockAll(lockOrder);
        try {
            TransferResult inside = caches.lookupIdempotency(transfer.txId());
            return inside != null ? inside : applyLockedTransfer(transfer);
        } finally {
            stripes.unlockAll(lockOrder);
        }
    }

    @Override
    public CompletableFuture<TransferResult> submit(LedgerTransfer transfer) {
        return submit(() -> executeAtomic(transfer));
    }

    CompletableFuture<TransferResult> submit(Supplier<TransferResult> operation) {
        return io.supply(operation).thenCompose(result -> result instanceof TransferResult.Committed paid
                ? confirm(paid).thenApply(ignored -> result) : CompletableFuture.completedFuture(result));
    }

    @Override
    public CompletableFuture<Void> confirm(TransferResult.Committed paid) {
        return io.run(() -> batcher.flushWhile(() -> caches.pending(paid.txId())));
    }

    @Override
    public TransferResult setBalance(
            UUID txId, String sourcePlugin, @Nullable UUID actorId,
            AccountId account, CurrencyId currency, long targetMinor, String note
    ) {
        if (targetMinor < 0L) return new TransferResult.Rejected(txId, EconomyError.INVALID_AMOUNT, "Negative target");
        CurrencySpec spec = currencies().find(currency);
        if (spec == null) return new TransferResult.Rejected(txId, EconomyError.UNKNOWN_CURRENCY, currency.code());
        long maxBalance = spec.rules().maxBalanceMinor();
        if (targetMinor > maxBalance) return new TransferResult.Rejected(txId, EconomyError.BALANCE_CAP_EXCEEDED, "Cap exceeded");
        int[] order = stripes.orderFor(txId, account);
        stripes.lockAll(order);
        try {
            var replay = caches.lookupIdempotency(txId);
            if (replay != null) return replay;
            long delta = targetMinor - balanceMinor(account, currency);
            return applyLockedTransfer(new LedgerTransfer(
                    txId, TxChannel.ADMIN, sourcePlugin, actorId,
                    List.of(new LedgerTransfer.Leg(account, currency, delta, true, maxBalance)), note
            ));
        } finally {
            stripes.unlockAll(order);
        }
    }

    private TransferResult applyLockedTransfer(LedgerTransfer transfer) {
        Object2LongLinkedOpenHashMap<BalanceKey> staged = new Object2LongLinkedOpenHashMap<>(transfer.legs().size());
        for (LedgerTransfer.Leg leg : transfer.legs()) {
            TransferResult.Rejected err = stageLeg(transfer.txId(), leg, staged);
            if (err != null) return err;
        }
        return commitStagedTransfer(transfer, staged);
    }

    private TransferResult.@Nullable Rejected stageLeg(
            UUID txId, LedgerTransfer.Leg leg, Object2LongLinkedOpenHashMap<BalanceKey> staged
    ) {
        if (currencies().find(leg.currency()) == null) {
            return new TransferResult.Rejected(txId, EconomyError.UNKNOWN_CURRENCY, leg.currency().code());
        }
        BalanceKey key = new BalanceKey(leg.account(), leg.currency());
        long base = staged.containsKey(key) ? staged.getLong(key) : balanceMinor(leg.account(), leg.currency());
        long next;
        try {
            next = Math.addExact(base, leg.deltaMinor());
        } catch (ArithmeticException overflow) {
            return new TransferResult.Rejected(txId, EconomyError.BALANCE_CAP_EXCEEDED, "Balance overflow");
        }
        if (leg.requireNonNegative() && next < 0L) {
            return new TransferResult.Rejected(txId, EconomyError.INSUFFICIENT_FUNDS, leg.account().ownerKey());
        }
        if (!leg.account().isSystem() && next > leg.maxBalanceMinor()) {
            return new TransferResult.Rejected(txId, EconomyError.BALANCE_CAP_EXCEEDED, leg.account().ownerKey());
        }
        staged.put(key, next);
        return null;
    }

    private TransferResult commitStagedTransfer(
            LedgerTransfer transfer, Object2LongLinkedOpenHashMap<BalanceKey> staged
    ) {
        var deltas = new Object2LongLinkedOpenHashMap<BalanceKey>(staged.size());
        for (var leg : transfer.legs()) {
            deltas.addTo(new BalanceKey(leg.account(), leg.currency()), leg.deltaMinor());
        }
        var committed = new TransferResult.Committed(transfer.txId(), staged, false, deltas);
        var write = new TransactionWrite(transfer, staged, System.currentTimeMillis());
        try {
            batcher.enqueue(write);
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            return new TransferResult.Rejected(transfer.txId(), EconomyError.STORAGE_BUSY, "Write backlog at capacity");
        }
        for (var entry : staged.object2LongEntrySet()) {
            outstanding.put(entry.getKey(), write);
            storeBalance(entry.getKey(), entry.getLongValue());
        }
        caches.rememberCommitted(transfer.txId(), committed);
        return committed;
    }

    private void storeBalance(BalanceKey key, long value) {
        if (key.account().type() == AccountId.Type.PLAYER && onlineGenerations.containsKey(key.account())) {
            onlineBalances.put(key, value);
        } else {
            coldBalances.put(key, value);
        }
    }

    private void persist(List<PersistOp> batch) {
        persistence.flushBatch(batch);
        for (var op : batch) {
            if (!(op instanceof TransactionWrite write)) continue;
            for (var key : write.staged().keySet()) {
                // The drain can finish before the producer has published its in-memory balances.
                int stripe = stripes.stripeOf(key.account());
                stripes.lockSingle(stripe);
                try {
                    outstanding.remove(key, write);
                } finally {
                    stripes.unlockSingle(stripe);
                }
            }
            caches.persisted(write.transfer().txId());
        }
    }
}
