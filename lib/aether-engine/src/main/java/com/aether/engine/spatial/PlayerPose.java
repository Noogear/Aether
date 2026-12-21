package com.aether.engine.spatial;

import com.aether.core.spatial.PackedPos;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Reusable zero-allocation pose carrier populated by {@link PlayerSpatialService#readPose(UUID, PlayerPose)}
 * on hot 20Hz ticks (pet gestures, jump impulses, shoulder follow) without heap allocation.
 */
public final class PlayerPose {

    private @Nullable UUID playerId;
    private @Nullable UUID worldId;
    private double x;
    private double y;
    private double z;
    private float yaw;
    private float pitch;
    private boolean onGround = true;
    private long poseSeq;

    void assign(
            UUID playerId, UUID worldId, double x, double y, double z,
            float yaw, float pitch, boolean onGround, long poseSeq
    ) {
        this.playerId = playerId;
        this.worldId = worldId;
        this.x = x;
        this.y = y;
        this.z = z;
        this.yaw = yaw;
        this.pitch = pitch;
        this.onGround = onGround;
        this.poseSeq = poseSeq;
    }

    public @Nullable UUID playerId() { return playerId; }
    public @Nullable UUID worldId() { return worldId; }
    public double x() { return x; }
    public double y() { return y; }
    public double z() { return z; }
    public float yaw() { return yaw; }
    public float pitch() { return pitch; }
    public boolean onGround() { return onGround; }
    public long poseSeq() { return poseSeq; }
    public int chunkX() { return ((int) Math.floor(x)) >> 4; }
    public int chunkZ() { return ((int) Math.floor(z)) >> 4; }
    public long chunkKey() { return PackedPos.packChunk(chunkX(), chunkZ()); }
}
