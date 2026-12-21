package com.aether.gameplay.protection;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import org.bukkit.World;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Spatial region resolver and quota cap aggregator coordinating caps across multiple plugins
 * without coupling consumers to Skyblock/Plot/Region implementations.
 */
@ThreadSafe
public final class RegionQuotaService implements AutoCloseable {

    public enum CapMergeMode {
        /** Highest non-negative cap across providers wins (most permissive). */
        MAX,
        /** Lowest non-negative cap across providers wins (most restrictive). */
        MIN,
        /** Highest-priority provider returning a non-negative cap wins immediately. */
        OVERRIDE
    }

    private static final Comparator<RegionQuotaProvider> ORDER = Comparator
            .comparingInt(RegionQuotaProvider::priority).reversed()
            .thenComparing(RegionQuotaProvider::id);

    private final Object writeLock = new Object();
    private volatile RegionQuotaProvider[] providers = new RegionQuotaProvider[0];

    public ResourceScope.Registration registerProvider(RegionQuotaProvider provider) {
        Objects.requireNonNull(provider, "provider");
        synchronized (writeLock) {
            List<RegionQuotaProvider> next = new ArrayList<>(providers.length + 1);
            for (RegionQuotaProvider existing : providers) {
                if (!existing.id().equals(provider.id())) next.add(existing);
            }
            next.add(provider);
            next.sort(ORDER);
            providers = next.toArray(RegionQuotaProvider[]::new);
        }
        return () -> unregisterProvider(provider.id());
    }

    public boolean unregisterProvider(String id) {
        Objects.requireNonNull(id, "id");
        synchronized (writeLock) {
            List<RegionQuotaProvider> next = new ArrayList<>(providers.length);
            for (RegionQuotaProvider existing : providers) {
                if (!existing.id().equals(id)) next.add(existing);
            }
            boolean removed = next.size() != providers.length;
            if (removed) providers = next.toArray(RegionQuotaProvider[]::new);
            return removed;
        }
    }

    /** Resolves the highest-priority claiming region, falling back to {@link RegionIdentity#world(String)}. */
    @HotPath
    public RegionIdentity resolveRegion(World world, int blockX, int blockY, int blockZ) {
        Objects.requireNonNull(world, "world");
        RegionQuotaProvider[] snapshot = this.providers;
        for (int i = 0; i < snapshot.length; i++) {
            RegionIdentity resolved = snapshot[i].resolveRegion(world, blockX, blockY, blockZ);
            if (resolved != null) {
                return resolved;
            }
        }
        return RegionIdentity.world(world.getName());
    }

    /** Aggregates caps from all participating providers using {@code mode}, falling back to {@code defaultCap}. */
    @HotPath
    public int resolveCap(RegionIdentity region, String quotaKey, int defaultCap, CapMergeMode mode) {
        Objects.requireNonNull(region, "region");
        Objects.requireNonNull(quotaKey, "quotaKey");
        Objects.requireNonNull(mode, "mode");
        boolean found = false;
        int merged = defaultCap;
        RegionQuotaProvider[] snapshot = this.providers;
        for (int i = 0; i < snapshot.length; i++) {
            int cap = snapshot[i].quotaCap(region, quotaKey);
            if (cap < 0) continue;
            if (mode == CapMergeMode.OVERRIDE) return cap;
            if (!found) {
                merged = cap;
                found = true;
            } else {
                merged = mode == CapMergeMode.MAX ? Math.max(merged, cap) : Math.min(merged, cap);
            }
        }
        return found ? merged : defaultCap;
    }

    /** Overflow-safe quota check verifying whether {@code currentCount + delta} stays within the resolved cap. */
    @HotPath
    public boolean canAdd(
            RegionIdentity region, String quotaKey, int currentCount, int delta, int defaultCap, CapMergeMode mode
    ) {
        if (delta <= 0) return true;
        int cap = resolveCap(region, quotaKey, defaultCap, mode);
        if (cap == Integer.MAX_VALUE) return true;
        return (long) currentCount + (long) delta <= (long) cap;
    }

    @Override
    public void close() {
        synchronized (writeLock) {
            providers = new RegionQuotaProvider[0];
        }
    }
}
