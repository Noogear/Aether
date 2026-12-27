package com.aether.engine.internal;

import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Engine-internal capability interface exposing Netty connection state and packet observer wiring
 * from {@code SessionRegistry} without leaking NMS or Netty types in public APIs.
 */
public interface SessionInternalAccess {

    /** Native view of one session. Identity survives UUID reuse and expires when PLAY ends. */
    interface PlaySession {
        UUID playerId();
        @Nullable Connection playConnection();
    }

    @Nullable Connection connectionOf(UUID playerId);

    /** Allows a first world packet to establish a channel before the join event. */
    void prebind(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID initialWorld);

    void endPlaySession(UUID playerId, @Nullable Connection connection);

    @Nullable PlayerPacketObserver packetObserver();

    void setPacketObserver(@Nullable PlayerPacketObserver observer);
}
