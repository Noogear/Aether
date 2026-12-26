package com.aether.economy.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.session.AetherSession;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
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
import com.aether.core.kernel.ResourceScope.Registration;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Striped-lock ACID multi-currency ledger with tiered hot/cold balance caching and
 * stripe-synchronized online/offline handoff.
 */
final class MemoryBackedLedger implements EconomyLedgerService, AutoCloseable {


    private final Supplier<CurrencyRegistry> currencySupplier;
    private final LedgerPersistence persistence;
    private final WriteBehindBatcher<PersistOp> batcher;
    private final LedgerCaches caches;
    private final BackgroundIoExecutor io;
    private final ConcurrentHashMap<UUID, Runnable> notifications = new ConcurrentHashMap<>();
    private final AccountStripes stripes = new AccountStripes();
    private final AtomicReference<@Nullable LedgerRoutingPolicy> routingPolicy = new AtomicReference<>();

    private final ConcurrentHashMap<AccountId, AetherSession> sessions = new ConcurrentHashMap<>();
    private final KeyedCoalescer.SingleFlight<String> names = new KeyedCoalescer.SingleFlight<>();
    private final Cache<AccountId, FutureTask<Void>> loads = Caffeine.newBuilder().maximumSize(50_000).build();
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
        this.caches = new LedgerCaches(persistence, batcher, stripes);
        for (var spec : currencies().all()) {
            balanceMinor(AccountId.SYSTEM_FAUCET, spec.id());
            balanceMinor(AccountId.SYSTEM_SINK, spec.id());
        }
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
    @Override public @Nullable UUID findPlayerByName(String playerName) { return caches.findPlayerByName(playerName); }
    EconomyReportService reports() { return caches; }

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

    void flushPendingAsync() {
        batcher.flushIfPending();
        if (!notifications.isEmpty()) io.execute(this::retryNotifications);
    }

    void preload(UUID id) {
        warm(AccountId.player(id), null);
        caches.isPayBlocked(id);
    }

    void attach(AetherSession session, String name, java.util.concurrent.Executor lane) {
        UUID id = session.playerId();
        var account = AccountId.player(id);
        int stripe = stripes.stripeOf(account);
        stripes.lockSingle(stripe);
        try {
            if (sessions.put(account, session) == session) return;
        } finally {
            stripes.unlockSingle(stripe);
        }
        try {
            lane.execute(() -> loadSession(account, session, name));
        } catch (RuntimeException failure) {
            release(session);
            throw failure;
        }
    }

    private void loadSession(AccountId account, AetherSession session, String name) {
        if (sessions.get(account) != session) return;
        int stripe = stripes.stripeOf(account);
        try {
            warm(account, null);
            boolean blocked = caches.isPayBlocked(session.playerId());
            stripes.lockSingle(stripe);
            try {
                if (sessions.get(account) != session) return;
                caches.recordPlayerName(session.playerId(), name, blocked);
            } finally {
                stripes.unlockSingle(stripe);
            }
        } catch (RuntimeException error) {
            release(session);
            throw error;
        }
    }

    void release(AetherSession session) {
        var account = AccountId.player(session.playerId());
        int stripe = stripes.stripeOf(account);
        stripes.lockSingle(stripe);
        try {
            if (!sessions.remove(account, session)) return;
            for (CurrencySpec spec : currencies().all()) {
                BalanceKey key = new BalanceKey(account, spec.id());
                Long value = onlineBalances.get(key);
                if (value != null) {
                    coldBalances.put(key, value);
                    onlineBalances.remove(key);
                }
            }
        } finally {
            stripes.unlockSingle(stripe);
        }
    }

    @Override
    public long balanceMinor(AccountId account, CurrencyId currency) {
        currencies().require(currency);
        var key = new BalanceKey(account, currency);
        Long value;
        while ((value = cachedBalance(key)) == null) warm(account, key);
        return value;
    }

    private void warm(AccountId account, @Nullable BalanceKey miss) {
        var task = loads.get(account, id -> {
            // A previous load may have completed and removed its task since the initial cache miss.
            if (miss != null && cachedBalance(miss) != null) return null;
            return new FutureTask<>(() -> loadBalances(id), null);
        });
        // Claim queued Vault work inline so an I/O worker cannot wait on its own pool.
        if (task != null) runLoad(account, task);
    }

    private void runLoad(AccountId account, FutureTask<Void> task) {
        task.run();
        try {
            task.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Balance load interrupted", ex);
        } catch (java.util.concurrent.ExecutionException ex) {
            throw new java.util.concurrent.CompletionException(ex.getCause());
        } finally {
            if (task.isDone()) loads.asMap().remove(account, task);
        }
    }

    private void loadBalances(AccountId account) {
        int stripe = stripes.stripeOf(account);
        for (;;) {
            long version = stripes.version(stripe);
            var specs = currencies().all();
            boolean cold = specs.stream().anyMatch(spec -> cachedBalance(new BalanceKey(account, spec.id())) == null);
            var loaded = cold ? persistence.loadBalances(account) : null;
            stripes.lockSingle(stripe);
            try {
                boolean missing = false;
                for (CurrencySpec spec : specs) {
                    var key = new BalanceKey(account, spec.id());
                    Long value = cachedBalance(key);
                    if (value == null && loaded != null && stripes.version(stripe) == version) {
                        long initial = account.type() == AccountId.Type.PLAYER ? spec.rules().defaultBalanceMinor() : 0L;
                        value = loaded.getOrDefault(spec.id(), initial);
                    }
                    if (value == null) missing = true;
                    else storeBalance(key, value);
                }
                if (!missing) return;
            } finally {
                stripes.unlockSingle(stripe);
            }
        }
    }

    private @Nullable Long cachedBalance(BalanceKey key) {
        Long hot = onlineBalances.get(key);
        if (hot != null) return hot;
        Long cold = coldBalances.getIfPresent(key);
        if (cold != null) return cold;
        var write = outstanding.get(key);
        return write == null ? null : write.staged().getLong(key);
    }

    @Override public @Nullable Long balanceIfReady(AccountId account, CurrencyId currency) {
        BalanceKey key = new BalanceKey(account, currency);
        Long balance = cachedBalance(key);
        if (balance == null && loads.getIfPresent(account) == null) {
            var task = new FutureTask<Void>(() -> loadBalances(account), null);
            if (loads.asMap().putIfAbsent(account, task) == null) {
                try {
                    io.execute(() -> runLoad(account, task));
                } catch (RuntimeException failure) {
                    loads.asMap().remove(account, task);
                    throw failure;
                }
            }
        }
        return balance;
    }

    @Override public @Nullable UUID playerIfReady(String name) {
        UUID id = caches.cachedPlayer(name);
        if (id == null) {
            String key = name.toLowerCase(java.util.Locale.ROOT);
            if (!names.busy(key)) names.run(key, () -> io.run(() -> {
                UUID found = caches.findPlayerByName(key);
                if (found != null) warm(AccountId.player(found), null);
            }));
        }
        return id;
    }

    @Override
    public TransferResult tryNewTransfer(java.util.function.Function<UUID, LedgerTransfer> factory) {
        UUID id = caches.issueId();
        LedgerTransfer transfer = factory.apply(id);
        if (!id.equals(transfer.txId())) throw new IllegalArgumentException("Expected ledger-issued transaction ID");
        int[] order = stripes.orderFor(id, transfer.legs());
        if (!stripes.tryLockAll(order)) return new TransferResult.Rejected(id, EconomyError.STORAGE_BUSY, "Account busy");
        try {
            return applyLockedTransfer(transfer);
        } finally {
            stripes.unlockAll(order);
        }
    }

    @Override
    public TransferResult executeAtomic(LedgerTransfer transfer) {
        for (var leg : transfer.legs()) {
            if (currencies().find(leg.currency()) != null) balanceMinor(leg.account(), leg.currency());
        }
        return caches.transact(transfer.txId(), stripes.orderFor(transfer.txId(), transfer.legs()), () -> applyLockedTransfer(transfer));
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
        balanceMinor(account, currency);
        return caches.transact(txId, stripes.orderFor(txId, account), () -> {
            Long current = balanceIfReady(account, currency);
            if (current == null) return new TransferResult.Rejected(txId, EconomyError.STORAGE_BUSY, "Account loading");
            return applyLockedTransfer(new LedgerTransfer(txId, TxChannel.ADMIN, sourcePlugin, actorId,
                    List.of(new LedgerTransfer.Leg(account, currency, targetMinor - current, true, maxBalance)), note));
        });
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
        Long base = staged.containsKey(key) ? staged.getLong(key) : null;
        if (base == null) base = balanceIfReady(leg.account(), leg.currency());
        if (base == null) return new TransferResult.Rejected(txId, EconomyError.STORAGE_BUSY, "Account loading");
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
            stripes.changed(stripes.stripeOf(entry.getKey().account()));
        }
        caches.rememberCommitted(transfer.txId(), committed);
        return committed;
    }

    private void storeBalance(BalanceKey key, long value) {
        if (key.account().type() == AccountId.Type.PLAYER && sessions.containsKey(key.account())) {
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
