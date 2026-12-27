package com.aether.engine.internal;

import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket.AttributeSnapshot;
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

    /**
     * Returns {@code true} when at least one coarse position consumer is registered,
     * allowing Netty ingress to skip deadband evaluation when no coarse listeners exist.
     */
    default boolean tracksCoarsePosition() {
        return true;
    }

    /**
     * Unified Netty pose callback updating lock-free spatial pose state, chunk bucket membership
     * when {@code hasPosition} is set, and coarse position listeners when {@code emitCoarse} is set.
     */
    void onPlayerPose(
            UUID playerId, @Nullable Player player, @Nullable Connection connection,
            UUID worldId, double x, double y, double z, float yaw, float pitch, boolean onGround,
            boolean hasPosition, boolean emitCoarse
    );

    /**
     * Per-packet Netty client input update from MC 26.3 {@code ServerboundPlayerInputPacket}.
     * {@code inputFlags} uses {@code PlayerPose.INPUT_*} bitmasks; {@code jumpEdge} is {@code true}
     * strictly on rising edge ({@code jump && !prevJump}).
     */
    default void onPlayerInput(UUID playerId, @Nullable Connection conn, byte inputFlags, boolean jumpEdge) {}

    /** Complete self SCALE snapshot in connection write order, including transient modifiers. */
    default void onPlayerScale(UUID playerId, Player player, @Nullable Connection conn, AttributeSnapshot update) {}
}
