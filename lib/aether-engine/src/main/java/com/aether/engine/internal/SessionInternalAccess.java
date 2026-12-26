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

    @Nullable Connection connectionOf(UUID playerId);

    void bindChannel(UUID playerId, @Nullable Player player, @Nullable Connection connection, @Nullable UUID worldId);

    void endPlaySession(UUID playerId, @Nullable Connection connection);

    @Nullable PlayerPacketObserver packetObserver();

    void setPacketObserver(@Nullable PlayerPacketObserver observer);
}
