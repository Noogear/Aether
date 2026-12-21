package com.aether.engine.internal;

import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Engine-internal Netty-thread observer for zero-main-thread player position, chunk,
 * and world lifecycle tracking driven directly by the player's Netty EventLoop.
 * <p>
 * Strictly blocked from external modules ({@code aether-gameplay}, {@code aether-host}, {@code plugins/*})
 * by both {@code aether-guard} and L3 {@code BytecodeArchGuard}.
 */
public interface PlayerPacketObserver {

    void onPlayerWorldReset(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId);

    void onPlayerChunkSent(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId, int chunkX, int chunkZ);

    void onPlayerChunkForgotten(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId, int chunkX, int chunkZ);

    void onPlayerPosition(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId, double x, double y, double z);

    /**
     * High-frequency zero-deadband Netty pose update (position + yaw/pitch/onGround) for gesture,
     * jump-impulse, and shoulder-follow consumers without triggering coarse chunk visibility scans.
     */
    default void onPlayerPose(
            UUID playerId, @Nullable Player player, @Nullable Connection connection,
            UUID worldId, double x, double y, double z, float yaw, float pitch, boolean onGround
    ) {}

    void onPlayerDisconnected(UUID playerId);
}
