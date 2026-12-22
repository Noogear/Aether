package com.aether.engine.protocol;

import org.bukkit.inventory.EquipmentSlot;

import java.util.Objects;
import java.util.UUID;

/**
 * Immutable virtual-entity interaction event decoded directly from Paper 26.3
 * {@code ServerboundAttackPacket} / {@code ServerboundInteractPacket} with zero NMS exposure.
 */
public record VirtualInteraction(
        UUID playerId,
        int entityId,
        Kind kind,
        EquipmentSlot hand,
        boolean sneaking
) {
    /** Kind of client interaction performed against a virtual entity. */
    public enum Kind {
        ATTACK,
        INTERACT
    }

    public VirtualInteraction {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(hand, "hand");
    }
}
