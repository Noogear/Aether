package com.aether.engine.protocol;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SessionInternalAccess;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Outbound observer hook keeping {@code AetherSession} chunk residency and spatial observers synchronized.
 */
final class ChunkResidencyHook implements PacketHook {

    private final SessionInternalAccess sessions;
    private final Supplier<@Nullable PlayerPacketObserver> observerSupplier;

    ChunkResidencyHook(SessionInternalAccess sessions, Supplier<@Nullable PlayerPacketObserver> observerSupplier) {
        this.sessions = sessions;
        this.observerSupplier = observerSupplier;
    }

    @Override
    public Phase phase() {
        return Phase.OUTBOUND_OBSERVE;
    }

    @Override
    public void handle(PacketContext ctx) {
        UUID playerId = ctx.playerId();
        UUID worldId = ctx.worldId();
        if (playerId == null || worldId == null) {
            return;
        }
        Object pkt = ctx.packet();
        if (pkt instanceof ClientboundLevelChunkWithLightPacket chunk) {
            int cx = chunk.x();
            int cz = chunk.z();
            sessions.markChunkSent(playerId, worldId, PackedPos.packChunk(cx, cz));
            PlayerPacketObserver obs = observerSupplier.get();
            if (obs != null) {
                obs.onPlayerChunkSent(playerId, ctx.bukkitPlayer(), ctx.connection(), worldId, cx, cz);
            }
        } else if (pkt instanceof ClientboundForgetLevelChunkPacket forget) {
            var pos = forget.pos();
            int cx = pos.x();
            int cz = pos.z();
            sessions.markChunkForgotten(playerId, worldId, PackedPos.packChunk(cx, cz));
            PlayerPacketObserver obs = observerSupplier.get();
            if (obs != null) {
                obs.onPlayerChunkForgotten(playerId, ctx.bukkitPlayer(), ctx.connection(), worldId, cx, cz);
            }
        }
    }
}
