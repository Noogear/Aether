package com.aether.gameplay.permission;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Strongly-typed, event-driven per-player permission catalog cache created via
 * {@link PermissionService#createCatalogCache()} for large unlockable catalogs (pets, cosmetics,
 * titles, mounts).
 * <p>
 * Eliminates repeated O(N) permission scans on menu open / tab-completion / placeholder queries
 * while immediately invalidating a player's slice whenever LuckPerms emits
 * {@code UserDataRecalculateEvent} or when {@code catalogRevision} advances on config reload.
 *
 * @param <T> catalog item type (e.g. {@code PetDefinition})
 */
@ThreadSafe
public final class PermissionCatalogCache<T> implements AutoCloseable {

    private record CachedSlice<T>(long catalogRevision, long serviceEpoch, List<T> permitted) {}

    private final PermissionService service;
    private final Cache<UUID, CachedSlice<T>> cache;
    private final ResourceScope.Registration subscription;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    PermissionCatalogCache(PermissionService service, int maxEntries) {
        this.service = Objects.requireNonNull(service, "service");
        if (maxEntries < 16) {
            throw new IllegalArgumentException("maxEntries must be >= 16: " + maxEntries);
        }
        this.cache = Caffeine.newBuilder()
                .maximumSize(maxEntries)
                .expireAfter(service.dynamicExpiry())
                .build();
        this.subscription = service.onUserChanged(this::invalidate);
    }

    /**
     * Returns the cached permitted subset of {@code catalog} for {@code player} at O(1),
     * recomputing via {@link PermissionService#filterPermitted} using a single batch snapshot
     * only on cache miss, permission change, or {@code catalogRevision} change.
     */
    @HotPath
    public List<T> getOrFilter(
            Player player,
            long catalogRevision,
            Collection<T> catalog,
            Function<T, @Nullable String> permissionExtractor
    ) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(permissionExtractor, "permissionExtractor");
        UUID playerId = player.getUniqueId();
        long epoch = service.globalInvalidationEpoch();
        CachedSlice<T> cached = cache.getIfPresent(playerId);
        if (cached != null && cached.catalogRevision() == catalogRevision && cached.serviceEpoch() == epoch) {
            return cached.permitted();
        }
        List<T> filtered = service.filterPermitted(player, catalog, permissionExtractor);
        if (!closed.get()) {
            cache.put(playerId, new CachedSlice<>(catalogRevision, epoch, filtered));
        }
        return filtered;
    }

    public void invalidate(UUID playerId) {
        cache.invalidate(Objects.requireNonNull(playerId, "playerId"));
    }

    public void invalidateAll() {
        cache.invalidateAll();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            subscription.close();
            cache.invalidateAll();
        }
    }
}
