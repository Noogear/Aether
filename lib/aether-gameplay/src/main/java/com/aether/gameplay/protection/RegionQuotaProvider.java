package com.aether.gameplay.protection;

import org.bukkit.World;
import org.jspecify.annotations.Nullable;

/**
 * Pluggable spatial region &amp; numeric quota provider (e.g. {@code AetherSky} island minion/chest/shop caps).
 */
public interface RegionQuotaProvider {

    String id();

    /** Higher priority runs first; ties break deterministically by {@link #id()}. */
    default int priority() {
        return 0;
    }

    /** Returns the claiming region at {@code (world, blockX, blockY, blockZ)}, or {@code null} to abstain. */
    @Nullable RegionIdentity resolveRegion(World world, int blockX, int blockY, int blockZ);

    /**
     * Returns the cap for {@code quotaKey} in {@code region}, {@link Integer#MAX_VALUE} for unlimited,
     * or a negative number ({@code < 0}) to abstain.
     */
    default int quotaCap(RegionIdentity region, String quotaKey) {
        return -1;
    }
}
