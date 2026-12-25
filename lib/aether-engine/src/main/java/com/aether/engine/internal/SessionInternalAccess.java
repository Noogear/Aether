package com.aether.engine.internal;

import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Engine-internal capability interface exposing Netty connection state, chunk residency,
 * and container click ring buffers from {@code SessionRegistry} without leaking NMS or Netty
 * types in public APIs.
 */
public interface SessionInternalAccess {

    int PHASE_HANDSHAKE = 0;
    int PHASE_LOGIN = 1;
    int PHASE_CONFIGURATION = 2;
    int PHASE_PLAY = 3;
    int PHASE_CLOSED = 4;

    @Nullable Connection connectionOf(UUID playerId);

    @Nullable ContainerClickRing clickRingOf(UUID playerId);

    void bindChannel(UUID playerId, @Nullable Player player, @Nullable Connection connection, @Nullable UUID worldId);

    void setPhase(UUID playerId, int phaseOrdinal);

    void markChunkSent(UUID playerId, UUID worldId, long chunkKey);

    void markChunkForgotten(UUID playerId, UUID worldId, long chunkKey);

    void resetWorldChunks(UUID playerId, UUID worldId);

    void onChannelInactive(UUID playerId);
}
