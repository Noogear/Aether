package com.aether.engine.protocol;

import com.aether.engine.runtime.AetherScheduler;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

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

    /** Immutable input policy. Only the scheduler invokes the callback, on the actor's region. */
    public record EntityRoute(
            AetherScheduler scheduler, @Nullable EquipmentSlot requiredHand,
            @Nullable BiPredicate<UUID, Kind> filter,
            BiConsumer<Player, VirtualInteraction> handler
    ) implements Consumer<VirtualInteraction> {
        public EntityRoute(
                AetherScheduler scheduler, @Nullable EquipmentSlot requiredHand,
                BiConsumer<Player, VirtualInteraction> handler
        ) {
            this(scheduler, requiredHand, null, handler);
        }

        public boolean accepts(UUID id, Kind kind, EquipmentSlot hand) {
            return (requiredHand == null || hand == requiredHand)
                    && (filter == null || filter.test(id, kind));
        }

        void dispatch(Player actor, VirtualInteraction event) {
            scheduler.runOnEntity(actor, () -> {
                if (actor.isOnline() && actor.getUniqueId().equals(event.playerId())) handler.accept(actor, event);
            }, null);
        }

        @Override public void accept(VirtualInteraction event) {
            if (!accepts(event.playerId(), event.kind(), event.hand())) return;
            var player = org.bukkit.Bukkit.getPlayer(event.playerId());
            if (player != null) dispatch(player, event);
        }
    }
}
