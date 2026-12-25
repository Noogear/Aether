package com.aether.gameplay.protection;

import net.kyori.adventure.text.Component;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Pluggable region/island protection provider evaluated by {@link ProtectionService}.
 * Higher {@link #priority()} providers run first; any {@link ProviderDecision#DENY} vetoes immediately.
 */
public interface ProtectionProvider {

    /** Stable lowercase identifier (e.g. {@code "aethersky"}, {@code "worldguard"}). */
    String id();

    /** Higher priority runs first; ties break deterministically by {@link #id()}. */
    default int priority() {
        return 0;
    }

    /** Evaluates whether {@code action} is permitted at the target block coordinate. */
    ProviderDecision evaluate(UUID playerId, World world, int blockX, int blockY, int blockZ, ProtectionAction action);

    /** Evaluates {@code action} with an optional online {@link Player} reference for bypass checks. */
    default ProviderDecision evaluate(
            @Nullable Player onlinePlayer, UUID playerId, World world,
            int blockX, int blockY, int blockZ, ProtectionAction action
    ) {
        return evaluate(playerId, world, blockX, blockY, blockZ, action);
    }

    /**
     * Invoked only when an actual (non-pre-check) world mutation is permitted by protection checks.
     * Must never be triggered during pre-check validation or read-only queries.
     */
    default void onCommittedAction(
            UUID playerId, World world, int blockX, int blockY, int blockZ, ProtectionAction action
    ) {}

    /** Optional localized denial reason queried only when {@link #evaluate} returns {@link ProviderDecision#DENY}. */
    default @Nullable Component denyReason(
            UUID playerId, World world, int blockX, int blockY, int blockZ, ProtectionAction action
    ) {
        return null;
    }
}
