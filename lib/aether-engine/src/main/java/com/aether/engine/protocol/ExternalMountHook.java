package com.aether.engine.protocol;

import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;

import java.util.UUID;

/**
 * Outbound transform hook merging virtual passengers into {@link ClientboundSetPassengersPacket}
 * and replaying mounts after {@link ClientboundAddEntityPacket} (including bundle deduplication).
 */
final class ExternalMountHook implements PacketHook {

    private final ExternalMountRegistry externalMounts;

    ExternalMountHook(ExternalMountRegistry externalMounts) {
        this.externalMounts = externalMounts;
    }

    @Override
    public Phase phase() {
        return Phase.OUTBOUND_TRANSFORM;
    }

    @Override
    public void handle(PacketContext ctx) {
        if (!externalMounts.hasBindings()) {
            return;
        }
        Object pkt = ctx.packet();
        if (pkt instanceof ClientboundSetPassengersPacket pax) {
            ClientboundSetPassengersPacket merged = externalMounts.rewriteOutboundSetPassengers(ctx.playerId(), pax);
            if (merged != pax) {
                ctx.replacePacket(merged);
                if (ctx.inBundle()) {
                    ctx.recordBundleMergedVehicle(pax.getVehicle());
                }
            }
        } else if (pkt instanceof ClientboundAddEntityPacket add) {
            int entityId = add.getId();
            if (ctx.inBundle()) {
                ctx.recordBundleAddedEntity(entityId);
                return;
            }
            ClientboundSetPassengersPacket replay = externalMounts.replayAfterAddEntity(ctx.playerId(), entityId);
            if (replay != null) {
                ctx.addFollowUp(replay);
            }
        }
    }

    @Override
    public void onBundleComplete(PacketContext ctx) {
        if (!externalMounts.hasBindings()) {
            return;
        }
        int[] addedIds = ctx.bundleAddedIds();
        int count = ctx.bundleAddedCount();
        if (addedIds == null || count == 0) {
            return;
        }
        UUID viewerId = ctx.playerId();
        for (int i = 0; i < count; i++) {
            int entityId = addedIds[i];
            if (ctx.wasVehicleMergedInBundle(entityId)) {
                continue;
            }
            ClientboundSetPassengersPacket replay = externalMounts.replayAfterAddEntity(viewerId, entityId);
            if (replay != null) {
                ctx.addFollowUp(replay);
            }
        }
    }
}
