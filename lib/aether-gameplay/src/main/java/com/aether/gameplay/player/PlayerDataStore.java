package com.aether.gameplay.player;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.session.AetherSession;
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

        public Options {
            if (coldMaxEntries < 16) {
                throw new IllegalArgumentException("coldMaxEntries must be >= 16: " + coldMaxEntries);
            }
            Objects.requireNonNull(coldExpireAfterAccess, "coldExpireAfterAccess");
            if (coldExpireAfterAccess.isNegative() || coldExpireAfterAccess.isZero()) {
                throw new IllegalArgumentException("coldExpireAfterAccess must be positive: " + coldExpireAfterAccess);
            }
            if (batchSize < 1) {
                throw new IllegalArgumentException("batchSize must be >= 1: " + batchSize);
            }
            if (flushBatchLimit < 1) {
                throw new IllegalArgumentException("flushBatchLimit must be >= 1: " + flushBatchLimit);
            }
        }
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
    private volatile @Nullable SessionRegistry registry;
    private final PlayerDataStoreListener listener = new PlayerDataStoreListener(this::loadAndCacheCold);

    public PlayerDataStore(
            PlayerDataCodec<T> codec, BackgroundIoExecutor io, Options options, Consumer<Throwable> errorHandler
    ) {
        this.codec = Objects.requireNonNull(codec, "codec");
        this.io = Objects.requireNonNull(io, "io");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(errorHandler, "errorHandler");
        for (int i = 0; i < stripes.length; i++) stripes[i] = new ReentrantLock();
        this.cold = Caffeine.newBuilder()
                .maximumSize(options.coldMaxEntries())
                .expireAfterAccess(options.coldExpireAfterAccess())
                .build();
        this.batcher = new WriteBehindBatcher<>(
                io, options.batchSize(), options.flushBatchLimit(), this::flushDeduplicatedBatch, errorHandler
        );
    }

    /** Binds automatic quit flushing onto {@link SessionRegistry}. */
    public ResourceScope.Registration attachSessions(SessionRegistry sessions, ResourceScope scope) {
        Objects.requireNonNull(sessions, "sessions");
        Objects.requireNonNull(scope, "scope");
        registry = sessions;
        return sessions.addListener(new SessionListener() {
            @Override
            public void onQuit(AetherSession session) {
                releasePlayer(session.playerId(), sessions);
            }
        }, scope);
    }

    /** Binds a periodic background flush onto {@link AetherScheduler} (auto-cancelled on plugin unload). */
    public ResourceScope.Registration enableAutoFlush(AetherScheduler scheduler, long intervalMs) {
        Objects.requireNonNull(scheduler, "scheduler");
        if (intervalMs < 250L) {
            throw new IllegalArgumentException("intervalMs must be >= 250: " + intervalMs);
        }
        return scheduler.runAsyncRepeating(intervalMs, intervalMs, batcher::flushIfPending);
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

    /** Mutators run under the player stripe, including inline on a cache hit, and must not block. */
    public CompletableFuture<T> mutateAsync(UUID playerId, String fallbackName, UnaryOperator<T> mutator) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(fallbackName, "fallbackName");
        Objects.requireNonNull(mutator, "mutator");
        var lock = stripeFor(playerId);
        if (lock.tryLock()) {
            try {
                T data = getCached(playerId);
                if (data != null) {
                    return CompletableFuture.completedFuture(applyAndEnqueueLocked(playerId, sessions.get(playerId), data, mutator));
                }
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            } finally {
                lock.unlock();
            }
        }
        return io.supply(() -> {
            T loaded = loadAndCacheCold(playerId, fallbackName);
            lock.lock();
            try {
                T current = getCached(playerId);
                return applyAndEnqueueLocked(playerId, sessions.get(playerId), current != null ? current : loaded, mutator);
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
            slot.dirty = true;
        } else {
            cold.put(playerId, next);
        }
        // Enqueue inside stripe lock so FIFO deduplication order strictly matches mutation order
        return next;
    }

    /** Marks ownership before dispatch, so a quit can invalidate even a queued load. */
    public CompletableFuture<T> attachAsync(UUID playerId, String playerName) {
        var lock = stripeFor(playerId);
        long gen;
        AetherSession bound;
        lock.lock();
        try {
            var active = registry;
            bound = active == null ? null : active.find(playerId);
            if (active != null && bound == null) {
                return CompletableFuture.failedFuture(new IllegalStateException("No active session for " + playerId));
            }
            T hot = online.get(playerId);
            if (hot != null) return CompletableFuture.completedFuture(hot);
            gen = generationSeq.incrementAndGet();
            sessions.put(playerId, new SessionSlot(gen));
            T cached = getCached(playerId);
            if (cached != null) {
                online.put(playerId, cached);
                return CompletableFuture.completedFuture(cached);
            }
        } finally {
            lock.unlock();
        }
        return io.supply(() -> finishSession(playerId, playerName, gen, bound));
    }

    private T finishSession(UUID playerId, String playerName, long gen, @Nullable AetherSession bound) {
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
            var active = registry;
            if (bound != null && (active == null || active.find(playerId) != bound)) {
                sessions.remove(playerId, slot);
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
            return existing != null ? existing : loaded;
        } finally {
            lock.unlock();
        }
    }

    /** Atomically demotes a quitting player from L1 hot storage into L2 cold LRU and flushes dirty state. */
    public void releasePlayer(UUID playerId) {
        releasePlayer(playerId, null);
    }

    private void releasePlayer(UUID playerId, @Nullable SessionRegistry registry) {
        Objects.requireNonNull(playerId, "playerId");
        boolean shouldFlush = false;
        ReentrantLock lock = stripeFor(playerId);
        lock.lock();
        try {
            // A replacement PLAY session may have bound while the old session was detaching its slots.
            if (registry != null && registry.find(playerId) != null) return;
            SessionSlot removedSlot = sessions.remove(playerId);
            if (removedSlot != null) shouldFlush = removedSlot.dirty;
            T removed = online.remove(playerId);
            if (removed != null) cold.put(playerId, removed);
        } finally {
            lock.unlock();
        }
        if (shouldFlush) batcher.flushIfPending();
    }

    /** Registers Bukkit pre-login cache warming for this store; close handle to unregister. */
    public ResourceScope.Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        return listener.register(owner);
    }

    /** Shares pre-login cache warming with multi-account stores. */
    public static ResourceScope.Registration registerLoginHooks(
            Plugin owner, java.util.function.BiConsumer<UUID, String> preload) {
        return new PlayerDataStoreListener(preload).register(owner);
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
            } else cold.put(playerId, next);
            committedVersion.incrementAndGet();
        } finally {
            lock.unlock();
        }
    }
}
