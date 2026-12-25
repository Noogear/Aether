package com.aether.gameplay.protection;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.RegistryHub;
import org.bukkit.World;

import java.util.List;
import java.util.Objects;

/**
 * Spatial region resolver and quota cap aggregator coordinating caps across multiple plugins
 * without coupling consumers to Skyblock/Plot/Region implementations.
 */
@ThreadSafe
public final class RegionQuotaService implements AutoCloseable {

    /** Strategy for combining non-negative quota caps returned by multiple providers. */
    public enum CapMergeMode {
        /** Highest non-negative cap across providers wins (most permissive). */
        MAX,
        /** Lowest non-negative cap across providers wins (most restrictive). */
        MIN,
        /** Highest-priority provider returning a non-negative cap wins immediately. */
        OVERRIDE
    }

    private final AetherRegistry<RegionQuotaProvider> providers;

    public RegionQuotaService() {
        this.providers = AetherRegistry.create("region_quota_provider");
    }

    public RegionQuotaService(RegistryHub hub) {
        this.providers = Objects.requireNonNull(hub, "hub").getOrCreate(GameplayRegistries.REGION_QUOTA_PROVIDER);
    }

    public ResourceScope.Registration registerProvider(RegionQuotaProvider provider) {
        Objects.requireNonNull(provider, "provider");
        return providers.register(provider.id(), provider, provider.id(), provider.priority(), List.of());
    }

    public boolean unregisterProvider(String id) {
        return providers.unregister(Objects.requireNonNull(id, "id"));
    }

    /** Resolves the highest-priority claiming region, falling back to {@link RegionIdentity#world(String)}. */
    @HotPath
    public RegionIdentity resolveRegion(World world, int blockX, int blockY, int blockZ) {
        Objects.requireNonNull(world, "world");
        RegionQuotaProvider[] snapshot = providers.valuesArray(RegionQuotaProvider[]::new);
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
        if (defaultCap < 0) {
            throw new IllegalArgumentException("defaultCap must be >= 0: " + defaultCap);
        }
        boolean found = false;
        int merged = defaultCap;
        RegionQuotaProvider[] snapshot = providers.valuesArray(RegionQuotaProvider[]::new);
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
        Objects.requireNonNull(region, "region");
        Objects.requireNonNull(quotaKey, "quotaKey");
        Objects.requireNonNull(mode, "mode");
        if (currentCount < 0) {
            throw new IllegalArgumentException("currentCount must be >= 0: " + currentCount);
        }
        if (delta < 0) {
            throw new IllegalArgumentException("delta must be >= 0: " + delta);
        }
        if (defaultCap < 0) {
            throw new IllegalArgumentException("defaultCap must be >= 0: " + defaultCap);
        }
        if (delta == 0) return true;
        int cap = resolveCap(region, quotaKey, defaultCap, mode);
        if (cap == Integer.MAX_VALUE) return true;
        return (long) currentCount + (long) delta <= (long) cap;
    }

    @Override
    public void close() {
        providers.clear();
    }
}
