package com.aether.gameplay.hook;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.ExternalHooks;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.Plugin;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Classloader-safe permission, metadata, numeric limit, and batch catalog filtering service backed
 * by LuckPerms 5.5 when present (event-driven invalidation, single-snapshot batch checks, and
 * Folia-safe {@link Player#updateCommands()}) with graceful Bukkit fallback.
 */
@ThreadSafe
public final class PermissionService implements AutoCloseable {

    interface Backend extends AutoCloseable {
        boolean isLuckPerms();
        boolean hasPermission(Player player, String permission);
        default Predicate<String> batchChecker(Player player) { return perm -> hasPermission(player, perm); }
        CompletableFuture<Boolean> hasPermissionAsync(UUID playerId, String permission);
        UserMeta userMeta(Player player);
        CompletableFuture<UserMeta> userMetaAsync(UUID playerId);
        Map<String, Boolean> effectivePermissions(Player player);
        @Override void close();
    }

    @FunctionalInterface
    private interface ChangeListener { void onChanged(UUID playerId); }

    private record LimitKey(UUID playerId, NumericLimitPolicy policy) {}

    private volatile Backend backend;
    private final Duration cacheTtl;
    private final BiConsumer<Player, Runnable> entityDispatch;
    private final Cache<UUID, UserMeta> metaCache;
    private final Cache<LimitKey, Integer> limitCache;
    private final Object listenerLock = new Object();
    private volatile ChangeListener[] changeListeners = new ChangeListener[0];
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private @Nullable Listener deferredListener;

    public PermissionService(Plugin owner, AetherScheduler scheduler) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(scheduler, "scheduler");
        this.entityDispatch = (player, task) -> scheduler.runOnEntity(player, task, null);
        Backend resolved = ExternalHooks.LUCK_PERMS.isEnabled()
                ? LuckPermsBridge.tryCreate(owner, this::handleUserRecalculate)
                : null;
        this.backend = resolved != null ? resolved : BukkitFallbackBackend.INSTANCE;
        this.cacheTtl = this.backend.isLuckPerms() ? Duration.ofMinutes(10) : Duration.ofSeconds(5);
        this.metaCache = Caffeine.newBuilder().maximumSize(8_192).expireAfterWrite(cacheTtl).build();
        this.limitCache = Caffeine.newBuilder().maximumSize(16_384).expireAfterWrite(cacheTtl).build();
        if (!this.backend.isLuckPerms() && Bukkit.getServer() != null) {
            this.deferredListener = registerDeferredLuckPermsHook(owner);
        }
    }

    PermissionService(Backend backend, BiConsumer<Player, Runnable> entityDispatch, Duration cacheTtl) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.cacheTtl = Objects.requireNonNull(cacheTtl, "cacheTtl");
        this.entityDispatch = Objects.requireNonNull(entityDispatch, "entityDispatch");
        this.metaCache = Caffeine.newBuilder().maximumSize(4_096).expireAfterWrite(cacheTtl).build();
        this.limitCache = Caffeine.newBuilder().maximumSize(8_192).expireAfterWrite(cacheTtl).build();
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

    /**
     * Creates a strongly-typed {@link PermissionCatalogCache} automatically invalidated whenever
     * a player's permissions recalculate (ideal for pets, cosmetics, titles, and unlockable menus).
     */
    public <T> PermissionCatalogCache<T> createCatalogCache(int maxEntries) {
        return new PermissionCatalogCache<>(this, cacheTtl, maxEntries);
    }

    public <T> PermissionCatalogCache<T> createCatalogCache() { return createCatalogCache(4_096); }

    /** Subscribes to per-player permission recalculation / invalidation events. */
    public ResourceScope.Registration onUserChanged(Consumer<UUID> callback) {
        Objects.requireNonNull(callback, "callback");
        ChangeListener entry = callback::accept;
        synchronized (listenerLock) {
            ChangeListener[] prev = this.changeListeners;
            ChangeListener[] next = new ChangeListener[prev.length + 1];
            System.arraycopy(prev, 0, next, 0, prev.length);
            next[prev.length] = entry;
            this.changeListeners = next;
        }
        return () -> removeChangeListener(entry);
    }

    /** Async permission check safe for offline UUIDs (uses LuckPerms {@code UserManager#loadUser} when present). */
    public CompletableFuture<Boolean> hasPermissionAsync(UUID playerId, String permission) {
        return backend.hasPermissionAsync(Objects.requireNonNull(playerId, "playerId"), Objects.requireNonNull(permission, "permission"));
    }

    @HotPath
    public UserMeta userMeta(Player player) {
        Objects.requireNonNull(player, "player");
        UUID id = player.getUniqueId();
        UserMeta cached = metaCache.getIfPresent(id);
        if (cached != null) return cached;
        UserMeta loaded = backend.userMeta(player);
        metaCache.put(id, loaded);
        return loaded;
    }

    public CompletableFuture<UserMeta> userMetaAsync(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        UserMeta cached = metaCache.getIfPresent(playerId);
        if (cached != null) return CompletableFuture.completedFuture(cached);
        return backend.userMetaAsync(playerId).thenApply(loaded -> {
            metaCache.put(playerId, loaded);
            return loaded;
        });
    }

    public @Nullable String meta(Player player, String key) { return userMeta(player).metaValue(key); }
    public String primaryGroup(Player player) { return userMeta(player).primaryGroup(); }

    /** Resolves a cached numeric quota limit for {@code player} according to {@code policy}. */
    @HotPath
    public int resolveNumericLimit(Player player, NumericLimitPolicy policy) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(policy, "policy");
        LimitKey key = new LimitKey(player.getUniqueId(), policy);
        Integer cached = limitCache.getIfPresent(key);
        if (cached != null) return cached;
        UserMeta meta = userMeta(player);
        Map<String, Boolean> perms = backend.effectivePermissions(player);
        int resolved = policy.resolve(perm -> backend.hasPermission(player, perm), meta, perms);
        limitCache.put(key, resolved);
        return resolved;
    }

    public void invalidate(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        metaCache.invalidate(playerId);
        limitCache.asMap().keySet().removeIf(k -> k.playerId().equals(playerId));
        ChangeListener[] listeners = this.changeListeners;
        for (int i = 0; i < listeners.length; i++) listeners[i].onChanged(playerId);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Listener listener = deferredListener;
        deferredListener = null;
        if (listener != null) HandlerList.unregisterAll(listener);
        synchronized (listenerLock) { changeListeners = new ChangeListener[0]; }
        backend.close();
        metaCache.invalidateAll();
        limitCache.invalidateAll();
    }

    void upgradeBackend(Backend nextBackend) {
        if (closed.get()) { nextBackend.close(); return; }
        Backend prev = this.backend;
        this.backend = Objects.requireNonNull(nextBackend, "nextBackend");
        prev.close();
        metaCache.invalidateAll();
        limitCache.invalidateAll();
    }

    private void removeChangeListener(ChangeListener target) {
        synchronized (listenerLock) {
            ChangeListener[] prev = this.changeListeners;
            List<ChangeListener> next = new ArrayList<>(prev.length);
            for (ChangeListener l : prev) { if (l != target) next.add(l); }
            this.changeListeners = next.toArray(ChangeListener[]::new);
        }
    }

    private Listener registerDeferredLuckPermsHook(Plugin owner) {
        Listener listener = new Listener() {
            @EventHandler(priority = EventPriority.MONITOR)
            public void onPluginEnable(PluginEnableEvent event) {
                if (!ExternalHooks.LUCK_PERMS.pluginName().equals(event.getPlugin().getName())) return;
                HandlerList.unregisterAll(this);
                if (closed.get()) return;
                Backend lp = LuckPermsBridge.tryCreate(owner, PermissionService.this::handleUserRecalculate);
                if (lp != null) upgradeBackend(lp);
            }
        };
        Bukkit.getPluginManager().registerEvents(listener, owner);
        return listener;
    }

    void handleUserRecalculate(UUID playerId) {
        invalidate(playerId);
        Player online = Bukkit.getServer() != null ? Bukkit.getPlayer(playerId) : null;
        if (online != null && online.isOnline()) entityDispatch.accept(online, online::updateCommands);
    }

    private enum BukkitFallbackBackend implements Backend {
        INSTANCE;

        @Override public boolean isLuckPerms() { return false; }
        @Override public boolean hasPermission(Player player, String permission) { return player.hasPermission(permission); }

        @Override
        public CompletableFuture<Boolean> hasPermissionAsync(UUID playerId, String permission) {
            Player online = Bukkit.getServer() != null ? Bukkit.getPlayer(playerId) : null;
            return CompletableFuture.completedFuture(online != null && online.hasPermission(permission));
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
