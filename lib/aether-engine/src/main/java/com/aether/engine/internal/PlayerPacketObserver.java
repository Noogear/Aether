package com.aether.engine.internal;

import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Engine-internal Netty-thread observer for off-main-thread player position, chunk,
 * and world lifecycle tracking driven directly by the player's Netty EventLoop.
 * <p>
 * Strictly blocked from external modules ({@code aether-gameplay}, {@code aether-host}, {@code plugins/*})
 * by both {@code aether-guard} and L3 {@code BytecodeArchGuard}.
 */
public interface PlayerPacketObserver {

    byte INPUT_FORWARD = 1 << 0;
    byte INPUT_BACKWARD = 1 << 1;
    byte INPUT_LEFT = 1 << 2;
    byte INPUT_RIGHT = 1 << 3;
    byte INPUT_JUMP = 1 << 4;
    byte INPUT_SHIFT = 1 << 5;
    byte INPUT_SPRINT = 1 << 6;

    void onPlayerWorldReset(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId);

    void onPlayerChunkSent(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId, int chunkX, int chunkZ);

    void onPlayerChunkForgotten(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId, int chunkX, int chunkZ);

    void onPlayerPosition(UUID playerId, @Nullable Player player, @Nullable Connection connection, UUID worldId, double x, double y, double z);

    /**
     * Unfiltered per-packet Netty pose update (position + yaw/pitch/onGround) for gesture,
     * jump-impulse, and shoulder-follow consumers without triggering coarse chunk visibility scans.
     */
    default void onPlayerPose(
            UUID playerId, @Nullable Player player, @Nullable Connection connection,
            UUID worldId, double x, double y, double z, float yaw, float pitch, boolean onGround
    ) {}

    /**
     * Per-packet Netty client input update from MC 26.3 {@code ServerboundPlayerInputPacket}.
     * {@code inputFlags} uses {@code PlayerPose.INPUT_*} bitmasks; {@code jumpEdge} is {@code true}
     * strictly on rising edge ({@code jump && !prevJump}).
     */
    default void onPlayerInput(UUID playerId, byte inputFlags, boolean jumpEdge) {}

    /**
     * Returns {@code true} when at least one coarse position consumer is registered,
     * allowing Netty ingress to skip deadband math when no coarse listeners exist.
     */
    default boolean hasPositionObservers() {
        return true;
    }

    /**
     * Combined Netty pose and optional coarse-position callback so the hot path performs
     * a single SeqLock write and chunk-index check even when both channels fire together.
     */
    default void onPlayerPoseAndPosition(
            UUID playerId, @Nullable Player player, @Nullable Connection connection,
            UUID worldId, double x, double y, double z, float yaw, float pitch, boolean onGround,
            boolean hasPosition, boolean emitCoarse
    ) {
        onPlayerPose(playerId, player, connection, worldId, x, y, z, yaw, pitch, onGround);
        if (emitCoarse) {
            onPlayerPosition(playerId, player, connection, worldId, x, y, z);
        }
    }

    void onPlayerDisconnected(UUID playerId);

    default void onScaleChanged(Player player) {}
}
