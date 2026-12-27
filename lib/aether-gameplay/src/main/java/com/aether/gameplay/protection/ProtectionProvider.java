package com.aether.gameplay.protection;

import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Pluggable region/island protection provider evaluated by {@link ProtectionService}.
 * Higher {@link #priority()} providers run first; a denial vetoes immediately.
 */
public interface ProtectionProvider {

    /** Stable lowercase identifier (e.g. {@code "aethersky"}, {@code "worldguard"}). */
    String id();

    /** Higher priority runs first; ties break deterministically by {@link #id()}. */
    default int priority() {
        return 0;
    }

    /**
     * Returns null to abstain, otherwise a verdict bearing this provider's id. Reuse an immutable
     * allow verdict and render any denial from the same evaluation. Only onlinePlayer carries bypass.
     * Silent probes pass {@code explain=false} to avoid building a denial message.
     */
    @Nullable ProtectionVerdict evaluate(
            @Nullable Player onlinePlayer, UUID playerId, World world,
            int blockX, int blockY, int blockZ, ProtectionAction action, boolean explain
    );

    /**
     * Invoked only when an actual (non-pre-check) world mutation is permitted by protection checks.
     * Must never be triggered during pre-check validation or read-only queries.
     */
    default void onCommittedAction(
            UUID playerId, World world, int blockX, int blockY, int blockZ, ProtectionAction action
    ) {}
}
