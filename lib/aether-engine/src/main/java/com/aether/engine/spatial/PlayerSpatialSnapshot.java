package com.aether.engine.spatial;

import com.aether.core.spatial.PackedPos;

import java.util.UUID;

/**
 * Immutable zero-NMS snapshot of a tracked online player's world, coordinates, and high-frequency
 * head/ground pose updated directly from the player's Netty EventLoop without {@code PlayerMoveEvent}.
 */
public record PlayerSpatialSnapshot(
        UUID playerId,
        UUID worldId,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        boolean onGround
) {
    /** Backwards-compatible constructor omitting high-frequency rotation and ground state. */
    public PlayerSpatialSnapshot(
            UUID playerId, UUID worldId, double x, double y, double z, int chunkX, int chunkZ
    ) {
        this(playerId, worldId, x, y, z, 0.0F, 0.0F, true);
    }

    public int chunkX() {
        return ((int) Math.floor(x)) >> 4;
    }

    public int chunkZ() {
        return ((int) Math.floor(z)) >> 4;
    }

    public long chunkKey() {
        return PackedPos.packChunk(chunkX(), chunkZ());
    }

    public double distanceSquared2D(double ox, double oz) {
        double dx = x - ox;
        double dz = z - oz;
        return dx * dx + dz * dz;
    }

    public double distanceSquared3D(double ox, double oy, double oz) {
        double dx = x - ox;
        double dy = y - oy;
        double dz = z - oz;
        return dx * dx + dy * dy + dz * dz;
    }
}
