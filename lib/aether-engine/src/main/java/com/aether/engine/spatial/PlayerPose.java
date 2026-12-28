package com.aether.engine.spatial;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.PlayerPacketObserver;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * Reusable mutable pose carrier populated by {@link PlayerSpatialService#readPose(UUID, PlayerPose)}
 * on 20Hz ticks (pet gestures, jump impulses, shoulder follow, client input) without allocating per read.
 */
public final class PlayerPose {

    public static final byte INPUT_FORWARD = PlayerPacketObserver.INPUT_FORWARD;
    public static final byte INPUT_BACKWARD = PlayerPacketObserver.INPUT_BACKWARD;
    public static final byte INPUT_LEFT = PlayerPacketObserver.INPUT_LEFT;
    public static final byte INPUT_RIGHT = PlayerPacketObserver.INPUT_RIGHT;
    public static final byte INPUT_JUMP = PlayerPacketObserver.INPUT_JUMP;
    public static final byte INPUT_SHIFT = PlayerPacketObserver.INPUT_SHIFT;
    public static final byte INPUT_SPRINT = PlayerPacketObserver.INPUT_SPRINT;

    private @Nullable UUID playerId;
    private @Nullable UUID worldId;
    private double x;
    private double y;
    private double z;
    private float yaw;
    private float pitch;
    private boolean onGround = true;
    private byte inputFlags;
    private long jumpSeq;
    private long poseSeq;
    private double eyeHeight = Double.NaN;

    void assign(
            UUID playerId, UUID worldId, double x, double y, double z,
            float yaw, float pitch, boolean onGround, byte inputFlags, long jumpSeq, long poseSeq, double eyeHeight
    ) {
        if (this.playerId != playerId) this.playerId = playerId;
        if (this.worldId != worldId) this.worldId = worldId;
        this.x = x;
        this.y = y;
        this.z = z;
        this.yaw = yaw;
        this.pitch = pitch;
        this.onGround = onGround;
        this.inputFlags = inputFlags;
        this.jumpSeq = jumpSeq;
        this.poseSeq = poseSeq;
        this.eyeHeight = eyeHeight;
    }

    public @Nullable UUID playerId() { return playerId; }
    public @Nullable UUID worldId() { return worldId; }
    public double x() { return x; }
    public double y() { return y; }
    public double z() { return z; }
    public float yaw() { return yaw; }
    public float pitch() { return pitch; }
    public boolean onGround() { return onGround; }
    public byte inputFlags() { return inputFlags; }
    /** Monotonic counter incremented strictly on client jump-key rising edges (safe for multiple independent consumers). */
    public long jumpSeq() { return jumpSeq; }
    public long poseSeq() { return poseSeq; }
    /** Last tracked eye height, or NaN when unavailable. Independent of the packet sequence. */
    public double eyeHeight() { return eyeHeight; }
    public boolean forward() { return (inputFlags & INPUT_FORWARD) != 0; }
    public boolean backward() { return (inputFlags & INPUT_BACKWARD) != 0; }
    public boolean left() { return (inputFlags & INPUT_LEFT) != 0; }
    public boolean right() { return (inputFlags & INPUT_RIGHT) != 0; }
    public boolean jumping() { return (inputFlags & INPUT_JUMP) != 0; }
    public boolean sneaking() { return (inputFlags & INPUT_SHIFT) != 0; }
    public boolean sprinting() { return (inputFlags & INPUT_SPRINT) != 0; }
    public int chunkX() { return ((int) Math.floor(x)) >> 4; }
    public int chunkZ() { return ((int) Math.floor(z)) >> 4; }
    public long chunkKey() { return PackedPos.packChunk(chunkX(), chunkZ()); }
}
