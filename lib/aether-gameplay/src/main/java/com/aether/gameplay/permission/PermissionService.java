package com.aether.gameplay.permission;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherScheduler;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Permission, metadata, numeric limit, and batch catalog filtering service with pluggable
 * {@link Backend} adapters (such as LuckPerms in {@code aether-compat}) and Bukkit fallback.
 */
@ThreadSafe
public final class PermissionService implements AutoCloseable {

    /** Pluggable permission backend installed via {@link #installBackend(Backend)}. */
    public interface Backend extends AutoCloseable {
        /** Returns {@code true} when backed by LuckPerms event-driven permissions. */
        boolean isLuckPerms();

        /** Checks whether {@code player} holds {@code permission}. */
        boolean hasPermission(Player player, String permission);

        /** Captures a reusable permission predicate for batch catalog checks. */
        default Predicate<String> batchChecker(Player player) { return perm -> hasPermission(player, perm); }

        /** Checks a permission asynchronously for online or offline players. */
        CompletableFuture<Boolean> hasPermissionAsync(UUID playerId, String permission);

        /** Reads group and metadata snapshot for an online player. */
        UserMeta userMeta(Player player);

        /** Reads group and metadata snapshot asynchronously for online or offline players. */
        CompletableFuture<UserMeta> userMetaAsync(UUID playerId);

        /** Returns the effective permission map for {@code player}. */
        Map<String, Boolean> effectivePermissions(Player player);

        @Override
        void close();
    }

    private static final long LUCKPERMS_TTL_NANOS = Duration.ofMinutes(10).toNanos();
    private static final long FALLBACK_TTL_NANOS = Duration.ofSeconds(5).toNanos();

    private final Object backendLock = new Object();
    private volatile Backend backend;
    private final long fixedTtlNanos;
    private final BiConsumer<Player, Runnable> entityDispatch;
    private final Backend fallback;
    private final Cache<UUID, ConcurrentHashMap<String, CompletableFuture<Boolean>>> entitlementCache =
            Caffeine.newBuilder().maximumSize(8_192).expireAfter(dynamicExpiry()).build();
    private final com.github.benmanes.caffeine.cache.AsyncCache<UUID, UserMeta> metaCache;
    private final Cache<UUID, ConcurrentHashMap<NumericLimitPolicy, Integer>> limitCache;
    private final ConcurrentHashMap<Object, Consumer<UUID>> changeListeners = new ConcurrentHashMap<>();
    private final AtomicLong globalInvalidationEpoch = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** Creates a permission service defaulting to Bukkit fallback until a backend is installed. */
    public PermissionService(AetherScheduler scheduler) {
        Objects.requireNonNull(scheduler, "scheduler");
        this.entityDispatch = (player, task) -> scheduler.runOnEntity(player, task, null);
        this.fallback = new BukkitFallbackBackend(scheduler::supplyOnEntity);
        this.backend = fallback;
        this.fixedTtlNanos = 0L;
        this.metaCache = Caffeine.newBuilder().maximumSize(8_192).expireAfter(dynamicExpiry()).buildAsync();
        this.limitCache = Caffeine.newBuilder().maximumSize(8_192).expireAfter(dynamicExpiry()).build();
    }

    PermissionService(Backend backend, BiConsumer<Player, Runnable> entityDispatch, Duration cacheTtl) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.fixedTtlNanos = Objects.requireNonNull(cacheTtl, "cacheTtl").toNanos();
        this.entityDispatch = Objects.requireNonNull(entityDispatch, "entityDispatch");
        this.fallback = new BukkitFallbackBackend((player, task) -> CompletableFuture.completedFuture(task.get()));
        this.metaCache = Caffeine.newBuilder().maximumSize(4_096).expireAfter(dynamicExpiry()).buildAsync();
        this.limitCache = Caffeine.newBuilder().maximumSize(4_096).expireAfter(dynamicExpiry()).build();
    }

    public boolean isLuckPermsBacked() { return backend.isLuckPerms(); }

    @HotPath
    public boolean hasPermission(Player player, String permission) {
        return backend.hasPermission(Objects.requireNonNull(player, "player"), Objects.requireNonNull(permission, "permission"));
    }

    /**
     * Returns a batch permission predicate capturing LuckPerms' {@code CachedPermissionData} once
     * so checking hundreds of nodes in a loop avoids repeating adapter/context lookups.
     */
    @HotPath
    public Predicate<String> batchChecker(Player player) {
        return backend.batchChecker(Objects.requireNonNull(player, "player"));
    }

    /**
     * Filters {@code catalog} keeping entries whose extracted permission is null/blank or granted to
     * {@code player}, using a single {@link #batchChecker(Player)} snapshot across the entire loop.
     */
    @HotPath
    public <T> List<T> filterPermitted(
            Player player, Collection<T> catalog, Function<T, @Nullable String> permissionExtractor
    ) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(permissionExtractor, "permissionExtractor");
        if (catalog.isEmpty()) return List.of();
        Predicate<String> check = batchChecker(player);
        List<T> out = new ArrayList<>(Math.min(catalog.size(), 64));
        for (T item : catalog) {
            String perm = permissionExtractor.apply(item);
            if (perm == null || perm.isBlank() || check.test(perm)) out.add(item);
        }
        return List.copyOf(out);
    }

    /** Creates a typed {@link PermissionCatalogCache} auto-invalidated on permission recalculation. */
    public <T> PermissionCatalogCache<T> createCatalogCache(int maxEntries) {
        return new PermissionCatalogCache<>(this, maxEntries);
    }

    public <T> PermissionCatalogCache<T> createCatalogCache() { return createCatalogCache(4_096); }

    /** Subscribes to per-player permission recalculation / invalidation events. */
    public ResourceScope.Registration onUserChanged(Consumer<UUID> callback) {
        Objects.requireNonNull(callback, "callback");
        Object token = new Object();
        changeListeners.put(token, callback);
        return () -> changeListeners.remove(token);
    }

    /** Async permission check safe for offline UUIDs (uses LuckPerms {@code UserManager#loadUser} when present). */
    public CompletableFuture<Boolean> hasPermissionAsync(UUID playerId, String permission) {
        return backend.hasPermissionAsync(Objects.requireNonNull(playerId, "playerId"), Objects.requireNonNull(permission, "permission"));
    }

    /**
     * Coalesces offline lookups for fixed entitlement nodes, using the backend's invalidation and expiry.
     * Use {@link #hasPermissionAsync} for live authorization or dynamically supplied nodes.
     */
    public CompletableFuture<Boolean> entitlementAsync(UUID playerId, String permission) {
        var nodes = entitlementCache.get(playerId, ignored -> new ConcurrentHashMap<>(2));
        var lookup = nodes.get(permission);
        if (lookup == null) {
            lookup = nodes.computeIfAbsent(permission, key -> hasPermissionAsync(playerId, key));
            var current = lookup;
            lookup.whenComplete((granted, error) -> {
                if (error != null) nodes.remove(permission, current);
            });
        }
        return lookup.copy();
    }

    @HotPath
    public UserMeta userMeta(Player player) {
        Objects.requireNonNull(player, "player");
        UUID id = player.getUniqueId();
        UserMeta cached = metaCache.synchronous().getIfPresent(id);
        if (cached != null) return cached;
        // A synchronous entity read must never wait for offline I/O.
        return metaCache.asMap().compute(id, (ignored, inFlight) -> {
            if (inFlight != null && inFlight.state() == java.util.concurrent.Future.State.SUCCESS) return inFlight;
            return CompletableFuture.completedFuture(backend.userMeta(player));
        }).resultNow();
    }

    public CompletableFuture<UserMeta> userMetaAsync(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        return metaCache.get(playerId, (id, ignored) -> backend.userMetaAsync(id)).copy();
    }

    public @Nullable String meta(Player player, String key) { return userMeta(player).metaValue(key); }
    public String primaryGroup(Player player) { return userMeta(player).primaryGroup(); }

    /** Resolves a cached numeric quota limit for {@code player} according to {@code policy}. */
    @HotPath
    public int resolveNumericLimit(Player player, NumericLimitPolicy policy) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(policy, "policy");
        UUID playerId = player.getUniqueId();
        ConcurrentHashMap<NumericLimitPolicy, Integer> perPlayer = limitCache.get(playerId, ignored -> new ConcurrentHashMap<>(4));
        Integer cached = perPlayer.get(policy);
        if (cached != null) return cached;
        UserMeta meta = userMeta(player);
        Map<String, Boolean> perms = backend.effectivePermissions(player);
        int resolved = policy.resolve(perm -> backend.hasPermission(player, perm), meta, perms);
        perPlayer.put(policy, resolved);
        return resolved;
    }

    public void invalidate(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        metaCache.synchronous().invalidate(playerId);
        limitCache.invalidate(playerId);
        entitlementCache.invalidate(playerId);
        for (Consumer<UUID> listener : changeListeners.values()) listener.accept(playerId);
    }

    /** Clears all cached player metadata, numeric limit snapshots, and catalog slices across the server. */
    public void invalidateAll() {
        globalInvalidationEpoch.incrementAndGet();
        metaCache.synchronous().invalidateAll();
        limitCache.invalidateAll();
        entitlementCache.invalidateAll();
    }

    long globalInvalidationEpoch() { return globalInvalidationEpoch.get(); }

    long currentCacheTtlNanos() {
        if (fixedTtlNanos > 0L) return fixedTtlNanos;
        return backend.isLuckPerms() ? LUCKPERMS_TTL_NANOS : FALLBACK_TTL_NANOS;
    }

    <K, V> Expiry<K, V> dynamicExpiry() {
        return new Expiry<>() {
            @Override public long expireAfterCreate(K key, V value, long currentTime) { return currentCacheTtlNanos(); }
            @Override public long expireAfterUpdate(K key, V value, long currentTime, long currentDuration) { return currentCacheTtlNanos(); }
            @Override public long expireAfterRead(K key, V value, long currentTime, long currentDuration) { return currentDuration; }
        };
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Backend prev;
        synchronized (backendLock) {
            prev = this.backend;
            this.backend = fallback;
        }
        changeListeners.clear();
        prev.close();
        metaCache.synchronous().invalidateAll();
        limitCache.invalidateAll();
        entitlementCache.invalidateAll();
    }

    /**
     * Installs {@code nextBackend} and invalidates all cached permission snapshots.
     * Closing the returned handle restores the Bukkit fallback only if {@code nextBackend} is still active.
     */
    public ResourceScope.Registration installBackend(Backend nextBackend) {
        Objects.requireNonNull(nextBackend, "nextBackend");
        Backend prev;
        boolean accepted;
        synchronized (backendLock) {
            accepted = !closed.get();
            if (accepted) {
                prev = this.backend;
                this.backend = nextBackend;
            } else {
                prev = null;
            }
        }
        if (!accepted) {
            nextBackend.close();
            return () -> {};
        }
        if (prev != nextBackend) {
            prev.close();
        }
        invalidateAll();
        return () -> detachBackend(nextBackend);
    }

    private void detachBackend(Backend expected) {
        boolean detached;
        synchronized (backendLock) {
            detached = this.backend == expected;
            if (detached) {
                this.backend = fallback;
            }
        }
        if (detached) {
            expected.close();
            invalidateAll();
        }
    }

    /** Invalidates cached data for {@code playerId} and refreshes the player's command tree on-entity. */
    public void notifyUserRecalculated(UUID playerId) {
        invalidate(playerId);
        Player online = Bukkit.getServer() != null ? Bukkit.getPlayer(playerId) : null;
        if (online != null && online.isOnline()) entityDispatch.accept(online, online::updateCommands);
    }

    private record BukkitFallbackBackend(
            BiFunction<Player, Supplier<Boolean>, CompletableFuture<Boolean>> onEntity
    ) implements Backend {

        @Override public boolean isLuckPerms() { return false; }
        @Override public boolean hasPermission(Player player, String permission) { return player.hasPermission(permission); }

        @Override
        public CompletableFuture<Boolean> hasPermissionAsync(UUID playerId, String permission) {
            Player online = Bukkit.getServer() != null ? Bukkit.getPlayer(playerId) : null;
            return online == null ? CompletableFuture.completedFuture(false)
                    : onEntity.apply(online, () -> online.hasPermission(permission));
        }

        @Override public UserMeta userMeta(Player player) { return UserMeta.EMPTY; }
        @Override public CompletableFuture<UserMeta> userMetaAsync(UUID playerId) { return CompletableFuture.completedFuture(UserMeta.EMPTY); }

        @Override
        public Map<String, Boolean> effectivePermissions(Player player) {
            var effective = player.getEffectivePermissions();
            Map<String, Boolean> out = new HashMap<>(effective.size());
            for (PermissionAttachmentInfo info : effective) out.put(info.getPermission(), info.getValue());
            return out;
        }

        @Override public void close() {}
    }
}
