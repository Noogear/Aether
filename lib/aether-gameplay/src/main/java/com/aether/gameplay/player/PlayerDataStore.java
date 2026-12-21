package com.aether.gameplay.player;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.gameplay.player.PlayerDataCodec.DirtyEntry;
import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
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
 *   <li>{@link AsyncPlayerPreLoginEvent} async pre-loading with per-player session generations (zero
 *       mid-login disconnect leak and zero quick-reconnect eviction race).</li>
 *   <li>64-stripe {@link ReentrantLock} atomic join/quit/mutation handoff.</li>
 *   <li>Two-tier hot online {@link ConcurrentHashMap} + bounded {@link Caffeine} cold LRU cache.</li>
 *   <li>Deduplicated {@link WriteBehindBatcher} background batch persistence + automatic quit flush.</li>
 * </ul>
 */
@ThreadSafe
public final class PlayerDataStore<T> implements Listener, AutoCloseable {

    private static final int STRIPE_MASK = 63;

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
    private final ReentrantLock[] stripes = new ReentrantLock[STRIPE_MASK + 1];
    private final ConcurrentHashMap<UUID, SessionSlot> sessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, T> online = new ConcurrentHashMap<>();
    private final Cache<UUID, T> cold;

    public PlayerDataStore(PlayerDataCodec<T> codec, BackgroundIoExecutor io, Consumer<Throwable> errorHandler) {
        this(codec, io, Options.DEFAULT, errorHandler);
    }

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

    /** Binds a periodic background flush onto {@link AetherScheduler} (auto-cancelled on plugin unload). */
    public ResourceScope.Registration enableAutoFlush(AetherScheduler scheduler, long intervalMs) {
        Objects.requireNonNull(scheduler, "scheduler");
        long safeInterval = Math.max(250L, intervalMs);
        return scheduler.runAsyncRepeating(safeInterval, safeInterval, batcher::flushAsync);
    }

    @HotPath
    public @Nullable T getOnline(UUID playerId) { return online.get(playerId); }

    @HotPath
    public @Nullable T getCached(UUID playerId) {
        T hot = online.get(playerId);
        return hot != null ? hot : cold.getIfPresent(playerId);
    }

    public boolean isOnlineLoaded(UUID playerId) { return online.containsKey(playerId); }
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
            T current = isOnline ? online.get(playerId) : cold.getIfPresent(playerId);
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
                T current = slot != null ? online.get(playerId) : cold.getIfPresent(playerId);
                return applyAndEnqueueLocked(playerId, slot, current != null ? current : preloaded, mutator);
            } finally {
                lock.unlock();
            }
        });
    }

    private T applyAndEnqueueLocked(UUID playerId, @Nullable SessionSlot slot, T current, UnaryOperator<T> mutator) {
        T next = Objects.requireNonNull(mutator.apply(current), "mutator result");
        if (slot != null) {
            online.put(playerId, next);
            slot.dirty = true;
        } else {
            cold.put(playerId, next);
        }
        // Enqueue inside stripe lock so FIFO deduplication order strictly matches mutation order
        batcher.enqueue(new DirtyEntry<>(playerId, next));
        return next;
    }

    /**
     * Generation-guarded async preload: marks session active BEFORE slow DB I/O and verifies generation
     * match before inserting into L1 {@code online}, preventing mid-login disconnect memory leaks.
     */
    public T preloadPlayer(UUID playerId, String playerName) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(playerName, "playerName");
        long gen = generationSeq.incrementAndGet();
        ReentrantLock lock = stripeFor(playerId);
        lock.lock();
        try {
            sessions.put(playerId, new SessionSlot(gen));
            T hot = online.get(playerId);
            if (hot != null) return hot;
            T cachedCold = cold.getIfPresent(playerId);
            if (cachedCold != null) {
                online.put(playerId, cachedCold);
                return cachedCold;
            }
        } finally {
            lock.unlock();
        }

        T loaded = resolveFromStore(playerId, playerName);
        lock.lock();
        try {
            SessionSlot slot = sessions.get(playerId);
            if (slot == null || slot.generation != gen) {
                if (!online.containsKey(playerId)) cold.asMap().putIfAbsent(playerId, loaded);
                return loaded;
            }
            T existing = online.putIfAbsent(playerId, loaded);
            return existing != null ? existing : loaded;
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
        } finally {
            lock.unlock();
        }
        if (shouldFlush) batcher.flushAsync();
    }

    public CompletableFuture<Integer> flushAsync() { return batcher.flushAsync(); }
    public void flushNow() { batcher.flushNow(); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAsyncPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            preloadPlayer(event.getUniqueId(), event.getName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onConnectionClose(PlayerConnectionCloseEvent event) {
        UUID id = event.getPlayerUniqueId();
        if (Bukkit.getServer() == null || Bukkit.getPlayer(id) == null) {
            releasePlayer(id);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        if (!online.containsKey(id)) {
            String name = event.getPlayer().getName();
            io.execute(() -> preloadPlayer(id, name));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        releasePlayer(event.getPlayer().getUniqueId());
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(this);
        batcher.close();
        sessions.clear();
        online.clear();
        cold.invalidateAll();
    }

    private T loadAndCacheCold(UUID playerId, String fallbackName) {
        T hot = online.get(playerId);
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
            codec.saveBatch(rawBatch);
            return;
        }
        Map<UUID, DirtyEntry<T>> latest = new LinkedHashMap<>(rawBatch.size());
        for (DirtyEntry<T> entry : rawBatch) latest.put(entry.playerId(), entry);
        codec.saveBatch(new ArrayList<>(latest.values()));
    }

    private ReentrantLock stripeFor(UUID playerId) {
        long mix = playerId.getMostSignificantBits() ^ playerId.getLeastSignificantBits();
        int hash = (int) (mix ^ (mix >>> 32));
        return stripes[hash & STRIPE_MASK];
    }
}
