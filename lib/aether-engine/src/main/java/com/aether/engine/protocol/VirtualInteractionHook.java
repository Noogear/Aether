package com.aether.engine.protocol;

import ca.spottedleaf.concurrentutil.map.concurrent.ints.ConcurrentChainedInt2ObjectHashTable;
import com.aether.core.loop.ShardedEventLoopGroup;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.world.InteractionHand;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Inbound hook intercepting interactions and attacks targeting virtual entity IDs.
 */
final class VirtualInteractionHook implements PacketHook {

    private final ShardedEventLoopGroup loops;
    private final ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes;

    VirtualInteractionHook(
            ShardedEventLoopGroup loops,
            ConcurrentChainedInt2ObjectHashTable<Consumer<VirtualInteraction>> routes
    ) {
        this.loops = loops;
        this.routes = routes;
    }

    @Override
    public Phase phase() {
        return Phase.INBOUND;
    }

    @Override
    public int priority() {
        return -100;
    }

    @Override
    public void handle(PacketContext ctx) {
        if (routes.isEmpty()) {
            return;
        }
        Object pkt = ctx.packet();
        if (pkt instanceof ServerboundInteractPacket interact) {
            dispatchInteract(ctx, interact);
        } else if (pkt instanceof ServerboundAttackPacket attack) {
            dispatchAttack(ctx, attack);
        }
    }

    private void dispatchInteract(PacketContext ctx, ServerboundInteractPacket interact) {
        Consumer<VirtualInteraction> target = routes.get(interact.entityId());
        UUID playerId = target != null ? ctx.playerId() : null;
        if (target == null || playerId == null) {
            return;
        }
        EquipmentSlot slot = interact.hand() == InteractionHand.MAIN_HAND ? EquipmentSlot.HAND : EquipmentSlot.OFF_HAND;
        route(ctx, target, playerId, interact.entityId(), VirtualInteraction.Kind.INTERACT, slot, interact.usingSecondaryAction());
    }

    private void dispatchAttack(PacketContext ctx, ServerboundAttackPacket attack) {
        Consumer<VirtualInteraction> target = routes.get(attack.entityId());
        UUID playerId = target != null ? ctx.playerId() : null;
        if (target == null || playerId == null) {
            return;
        }
        route(ctx, target, playerId, attack.entityId(), VirtualInteraction.Kind.ATTACK, EquipmentSlot.HAND, ctx.pose().isSneaking());
    }

    private void route(
            PacketContext ctx,
            Consumer<VirtualInteraction> target,
            UUID playerId,
            int entityId,
            VirtualInteraction.Kind kind,
            EquipmentSlot hand,
            boolean sneaking
    ) {
        if (target instanceof VirtualInteraction.EntityRoute route) {
            Player actor = ctx.bukkitPlayer();
            if (actor != null && route.accepts(playerId, kind, hand)) {
                route.dispatch(actor, new VirtualInteraction(playerId, entityId, kind, hand, sneaking));
            }
        } else {
            var event = new VirtualInteraction(playerId, entityId, kind, hand, sneaking);
            loops.executeFor(playerId, () -> target.accept(event));
        }
        ctx.cancel();
    }
}
