package com.aether.gameplay.player;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.player.PlayerDataCodec.DirtyEntry;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * Generic Folia-safe player persistence store combining:
 * <ul>
 *   <li>Async pre-login pre-loading with per-player session generations (zero
 *       mid-login disconnect leak and zero quick-reconnect eviction race).</li>
 *   <li>64-stripe {@link ReentrantLock} atomic join/quit/mutation handoff.</li>
 *   <li>Two-tier hot online {@link ConcurrentHashMap} + bounded {@link Caffeine} cold LRU cache.</li>
 *   <li>Deduplicated {@link WriteBehindBatcher} background batch persistence + automatic quit flush.</li>
 * </ul>
 */
@ThreadSafe
public final class PlayerDataStore<T> implements AutoCloseable {

    private static final int STRIPE_MASK = 63;

    /** Tuning parameters governing cold cache capacity, expiration, and write-behind batching. */
    public record Options(int coldMaxEntries, Duration coldExpireAfterAccess, int batchSize, int flushBatchLimit) {
        public static final Options DEFAULT = new Options(20_000, Duration.ofMinutes(30), 256, 32);
    }

    private static final class SessionSlot {
        final long generation;
        boolean dirty;

        SessionSlot(long generation) {
            this.generation = generation;
        }
    }

    private final PlayerDataCodec<T> codec;
    private final BackgroundIoExecutor io;
    private final WriteBehindBatcher<DirtyEntry<T>> batcher;
    private final AtomicLong generationSeq = new AtomicLong();
    private final AtomicLong committedVersion = new AtomicLong();
    private final ReentrantLock[] stripes = new ReentrantLock[STRIPE_MASK + 1];
    private final ConcurrentHashMap<UUID, SessionSlot> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, DirtyEntry<T>> uncommitted = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, T> online = new ConcurrentHashMap<>();
    private final Cache<UUID, T> cold;
    private final PlayerDataStoreListener<T> listener = new PlayerDataStoreListener<>(this);
    private volatile @Nullable SessionRegistry sessionRegistry;
    private volatile @Nullable SessionKey<T> sessionDataKey;

    public PlayerDataStore(
            PlayerDataCodec<T> codec, BackgroundIoExecutor io, Options options, Consumer<Throwable> errorHandler
    ) {
        this.codec = Objects.requireNonNull(codec, "codec");
        this.io = Objects.requireNonNull(io, "io");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(errorHandler, "errorHandler");
        for (int i = 0; i < stripes.length; i++) stripes[i] = new ReentrantLock();
        this.cold = Caffeine.newBuilder()
                .maximumSize(Math.max(128, options.coldMaxEntries()))
                .expireAfterAccess(options.coldExpireAfterAccess())
                .build();
        this.batcher = new WriteBehindBatcher<>(
                io, options.batchSize(), options.flushBatchLimit(), this::flushDeduplicatedBatch, errorHandler
        );
    }

    /** Binds hot online state and automatic quit flushing onto {@link SessionRegistry}. */
    public ResourceScope.Registration attachSessions(SessionRegistry sessions, ResourceScope scope) {
        Objects.requireNonNull(sessions, "sessions");
        Objects.requireNonNull(scope, "scope");
        String slotId = "aether:data_store/" + UUID.randomUUID().toString().substring(0, 12);
        SessionKey<T> key = sessions.keys().register(slotId, null, null, false, scope);
        this.sessionRegistry = sessions;
        this.sessionDataKey = key;
        ResourceScope.Registration reg = sessions.addListener(new SessionListener() {
            @Override
            public void onJoin(AetherSession session, org.bukkit.entity.Player player) {
                T current = online.get(session.playerId());
                if (current != null) session.set(key, current);
            }

            @Override
            public void onQuit(AetherSession session) {
                releasePlayer(session.playerId());
            }
        }, scope);
        return () -> {
            reg.close();
            if (this.sessionDataKey == key) {
                this.sessionDataKey = null;
                this.sessionRegistry = null;
            }
        };
    }

    /** Binds a periodic background flush onto {@link AetherScheduler} (auto-cancelled on plugin unload). */
    public ResourceScope.Registration enableAutoFlush(AetherScheduler scheduler, long intervalMs) {
        Objects.requireNonNull(scheduler, "scheduler");
        long safeInterval = Math.max(250L, intervalMs);
        return scheduler.runAsyncRepeating(safeInterval, safeInterval, batcher::flushIfPending);
    }

    @HotPath
    public @Nullable T getOnline(UUID playerId) { return online.get(playerId); }

    @HotPath
    public @Nullable T getCached(UUID playerId) {
        T hot = online.get(playerId);
        if (hot != null) return hot;
        var pending = uncommitted.get(playerId);
        return pending != null ? pending.data() : cold.getIfPresent(playerId);
    }

    public int onlineCount() { return online.size(); }

    public CompletableFuture<T> loadAsync(UUID playerId, String fallbackName) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(fallbackName, "fallbackName");
        T cached = getCached(playerId);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        return io.supply(() -> loadAndCacheCold(playerId, fallbackName));
    }

    public T mutateLoaded(UUID playerId, UnaryOperator<T> mutator) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(mutator, "mutator");
        ReentrantLock lock = stripeFor(playerId);
        lock.lock();
        try {
            SessionSlot slot = sessions.get(playerId);
            boolean isOnline = slot != null;
            T current = isOnline ? online.get(playerId) : getCached(playerId);
            if (current == null) {
                throw new IllegalStateException("Player data not loaded in cache for " + playerId);
            }
            return applyAndEnqueueLocked(playerId, slot, current, mutator);
        } finally {
            lock.unlock();
        }
    }

    public CompletableFuture<T> mutateAsync(UUID playerId, String fallbackName, UnaryOperator<T> mutator) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(fallbackName, "fallbackName");
        Objects.requireNonNull(mutator, "mutator");
        return io.supply(() -> {
            T preloaded = getCached(playerId);
            if (preloaded == null) preloaded = loadAndCacheCold(playerId, fallbackName);
            ReentrantLock lock = stripeFor(playerId);
            lock.lock();
            try {
                SessionSlot slot = sessions.get(playerId);
                T current = slot != null ? online.get(playerId) : getCached(playerId);
                return applyAndEnqueueLocked(playerId, slot, current != null ? current : preloaded, mutator);
            } finally {
                lock.unlock();
            }
        });
    }

    private T applyAndEnqueueLocked(UUID playerId, @Nullable SessionSlot slot, T current, UnaryOperator<T> mutator) {
        T next = Objects.requireNonNull(mutator.apply(current), "mutator result");
        if (current == next) return current;
        var entry = new DirtyEntry<>(playerId, next, generationSeq.incrementAndGet());
        batcher.enqueue(entry);
        uncommitted.put(playerId, entry);
        if (slot != null) {
            online.put(playerId, next);
            mirrorSession(playerId, next);
            slot.dirty = true;
        } else {
            cold.put(playerId, next);
        }
        // Enqueue inside stripe lock so FIFO deduplication order strictly matches mutation order
        return next;
    }

    /**
     * Generation-guarded async preload: marks session active BEFORE slow DB I/O and verifies generation
     * match before inserting into L1 {@code online}, preventing mid-login disconnect memory leaks.
     */
    public T preloadPlayer(UUID playerId, String playerName) {
        long gen = beginSession(playerId);
        return finishSession(playerId, playerName, gen);
    }

    /** Marks ownership before dispatch, so a quit can invalidate even a queued load. */
    public CompletableFuture<T> attachAsync(UUID playerId, String playerName) {
        T hot = online.get(playerId);
        if (hot != null) return CompletableFuture.completedFuture(hot);
        long gen = beginSession(playerId);
        return io.supply(() -> finishSession(playerId, playerName, gen));
    }

    private long beginSession(UUID playerId) {
        var lock = stripeFor(playerId);
        lock.lock();
        try {
            long gen = generationSeq.incrementAndGet();
            sessions.put(playerId, new SessionSlot(gen));
            return gen;
        } finally {
            lock.unlock();
        }
    }

    private T finishSession(UUID playerId, String playerName, long gen) {
        var lock = stripeFor(playerId);
        long beforeLoad = committedVersion.get();
        T loaded = loadAndCacheCold(playerId, playerName);
        lock.lock();
        try {
            SessionSlot slot = sessions.get(playerId);
            if (slot == null || slot.generation != gen) {
                if (!online.containsKey(playerId)) cold.asMap().putIfAbsent(playerId, loaded);
                return loaded;
            }
            var pending = uncommitted.get(playerId);
            if (pending != null) {
                loaded = pending.data();
            } else if (committedVersion.get() != beforeLoad) {
                T fresh = cold.getIfPresent(playerId);
                if (fresh != null) {
                    loaded = fresh;
                }
            }
            T existing = online.putIfAbsent(playerId, loaded);
            T active = existing != null ? existing : loaded;
            mirrorSession(playerId, active);
            return active;
        } finally {
            lock.unlock();
        }
    }

    /** Atomically demotes a quitting player from L1 hot storage into L2 cold LRU and flushes dirty state. */
    public void releasePlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        boolean shouldFlush = false;
        ReentrantLock lock = stripeFor(playerId);
        lock.lock();
        try {
            SessionSlot removedSlot = sessions.remove(playerId);
            if (removedSlot != null) shouldFlush = removedSlot.dirty;
            T removed = online.remove(playerId);
            if (removed != null) cold.put(playerId, removed);
            mirrorSession(playerId, null);
        } finally {
            lock.unlock();
        }
        if (shouldFlush) batcher.flushIfPending();
    }

    /** Registers Bukkit login/quit persistence hooks for this store; close handle to unregister. */
    public ResourceScope.Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        owner.getServer().getPluginManager().registerEvents(listener, owner);
        return () -> HandlerList.unregisterAll(listener);
    }

    public CompletableFuture<Integer> flushAsync() { return batcher.flushAsync(); }
    public void flushNow() { batcher.flushNow(); }

    @Override
    public void close() {
        HandlerList.unregisterAll(listener);
        batcher.close();
        sessions.clear();
        online.clear();
        cold.invalidateAll();
    }

    private T loadAndCacheCold(UUID playerId, String fallbackName) {
        T hot = getCached(playerId);
        if (hot != null) return hot;
        // Single-flight load via Caffeine prevents offline cold-cache DB stampedes
        return Objects.requireNonNull(cold.get(playerId, id -> resolveFromStore(id, fallbackName)), "loaded");
    }

    private T resolveFromStore(UUID playerId, String playerName) {
        T loaded = codec.load(playerId);
        return loaded != null ? loaded : Objects.requireNonNull(codec.createDefault(playerId, playerName), "createDefault");
    }

    private void flushDeduplicatedBatch(List<DirtyEntry<T>> rawBatch) {
        if (rawBatch.size() <= 1) {
            saveSnapshots(rawBatch);
            return;
        }
        Map<UUID, DirtyEntry<T>> latest = new LinkedHashMap<>(rawBatch.size());
        for (DirtyEntry<T> entry : rawBatch) latest.put(entry.playerId(), entry);
        saveSnapshots(new ArrayList<>(latest.values()));
    }

    private ReentrantLock stripeFor(UUID playerId) {
        long mix = playerId.getMostSignificantBits() ^ playerId.getLeastSignificantBits();
        int hash = (int) (mix ^ (mix >>> 32));
        return stripes[hash & STRIPE_MASK];
    }

    public int pendingWrites() { return batcher.pendingEstimate(); }

    private void saveSnapshots(List<DirtyEntry<T>> snapshots) {
        codec.saveBatch(snapshots);
        for (var entry : snapshots) {
            UUID id = entry.playerId();
            var lock = stripeFor(id);
            lock.lock();
            try {
                var latest = uncommitted.get(id);
                if (latest != null && latest.sequence() == entry.sequence()) uncommitted.remove(id);
            } finally {
                lock.unlock();
            }
        }
    }

    /** Applies fields already committed in a separate transaction without scheduling a second write. */
    public void publishCommitted(UUID playerId, UnaryOperator<T> update) {
        var lock = stripeFor(playerId);
        lock.lock();
        try {
            T current = getCached(playerId);
            if (current == null) return;
            T next = Objects.requireNonNull(update.apply(current));
            var pending = uncommitted.get(playerId);
            if (pending != null) uncommitted.put(playerId, new DirtyEntry<>(playerId, next, pending.sequence()));
            if (online.containsKey(playerId)) {
                online.put(playerId, next);
                mirrorSession(playerId, next);
            } else cold.put(playerId, next);
            committedVersion.incrementAndGet();
        } finally {
            lock.unlock();
        }
    }

    private void mirrorSession(UUID playerId, @Nullable T value) {
        SessionRegistry reg = this.sessionRegistry;
        SessionKey<T> key = this.sessionDataKey;
        if (reg == null || key == null) return;
        AetherSession session = reg.find(playerId);
        if (session != null) session.set(key, value);
    }
}
