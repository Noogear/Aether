package com.aether.engine.spatial;

import com.aether.core.spatial.PackedPos;

import java.util.UUID;

/**
 * Immutable snapshot of a tracked online player's world, coordinates, and high-frequency
 * head pose, ground state, input flags and sequence numbers from the player's Netty EventLoop.
 * Eye height combines entity pose dimensions and self scale updates, and is NaN when unavailable.
 */
public record PlayerSpatialSnapshot(
        UUID playerId,
        UUID worldId,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        boolean onGround,
        byte inputFlags,
        long jumpSeq,
        long poseSeq,
        double eyeHeight
) {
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
