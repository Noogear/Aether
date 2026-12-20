package com.aether.engine.spatial;

import com.aether.core.spatial.PackedPos;

import java.util.UUID;

/**
 * Immutable zero-NMS snapshot of a tracked online player's world, coordinates, and chunk position,
 * updated directly from the player's Netty EventLoop without main-thread {@code PlayerMoveEvent} hooks.
 */
public record PlayerSpatialSnapshot(
        UUID playerId,
        UUID worldId,
        double x,
        double y,
        double z,
        int chunkX,
        int chunkZ
) {
    public long chunkKey() {
        return PackedPos.packChunk(chunkX, chunkZ);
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
