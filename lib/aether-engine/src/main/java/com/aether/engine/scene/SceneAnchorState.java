package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Package-private anchor pose, quantized {@link VecDeltaCodec} delta tracker, and chunk-key state
 * for {@link ManagedScene}. Separates position/rotation quantization from scene lifecycle and viewer logic.
 */
@ThreadSafe
final class SceneAnchorState {

    record MoveStep(
            @Nullable VecDelta delta,
            boolean bodyRotChanged,
            boolean headRotChanged,
            long prevChunkKey,
            long nextChunkKey
    ) {
        boolean chunkChanged() {
            return prevChunkKey != nextChunkKey;
        }
    }

    private final VecDeltaCodec codec = new VecDeltaCodec();
    private volatile double x;
    private volatile double y;
    private volatile double z;
    private volatile float yaw;
    private volatile float pitch;
    private volatile float headYaw;
    private byte packedYaw;
    private byte packedPitch;
    private byte packedHeadYaw;
    private volatile long chunkKey;

    SceneAnchorState(ManagedScene.Pose initial) {
        this.x = initial.x();
        this.y = initial.y();
        this.z = initial.z();
        this.yaw = initial.yaw();
        this.pitch = initial.pitch();
        this.headYaw = initial.yaw();
        this.packedYaw = Mth.packDegrees(initial.yaw());
        this.packedPitch = Mth.packDegrees(initial.pitch());
        this.packedHeadYaw = this.packedYaw;
        this.codec.setBase(new Vec3(x, y, z));
        this.chunkKey = PackedPos.packChunkFromBlock((int) Math.floor(x), (int) Math.floor(z));
    }

    double x() { return x; }
    double y() { return y; }
    double z() { return z; }
    float yaw() { return yaw; }
    float pitch() { return pitch; }
    float headYaw() { return headYaw; }
    long chunkKey() { return chunkKey; }

    /** Advances anchor position and rotations, returning the quantized delta and chunk transition. */
    MoveStep advance(double nextX, double nextY, double nextZ, float nextYaw, float nextPitch, float nextHeadYaw) {
        byte nextPy = Mth.packDegrees(nextYaw);
        byte nextPp = Mth.packDegrees(nextPitch);
        byte nextPh = Mth.packDegrees(nextHeadYaw);
        boolean bodyRotChanged = nextPy != this.packedYaw || nextPp != this.packedPitch;
        boolean headRotChanged = nextPh != this.packedHeadYaw;

        VecDelta delta = advancePosition(nextX, nextY, nextZ);
        this.yaw = nextYaw;
        this.pitch = nextPitch;
        this.headYaw = nextHeadYaw;
        this.packedYaw = nextPy;
        this.packedPitch = nextPp;
        this.packedHeadYaw = nextPh;

        long prevChunk = this.chunkKey;
        long nextChunk = prevChunk;
        if (delta != VecDelta.ZERO) {
            nextChunk = PackedPos.packChunkFromBlock((int) Math.floor(this.x), (int) Math.floor(this.z));
            this.chunkKey = nextChunk;
        }
        return new MoveStep(delta, bodyRotChanged, headRotChanged, prevChunk, nextChunk);
    }

    /** Updates head yaw independently; returns {@code true} when the packed protocol angle changed. */
    boolean advanceHeadYaw(float nextHeadYaw) {
        byte nextPh = Mth.packDegrees(nextHeadYaw);
        boolean changed = nextPh != this.packedHeadYaw;
        this.headYaw = nextHeadYaw;
        this.packedHeadYaw = nextPh;
        return changed;
    }

    private @Nullable VecDelta advancePosition(double nextX, double nextY, double nextZ) {
        Vec3 target = new Vec3(nextX, nextY, nextZ);
        long qdx = codec.encodeX(target);
        long qdy = codec.encodeY(target);
        long qdz = codec.encodeZ(target);
        if (qdx == 0L && qdy == 0L && qdz == 0L) return VecDelta.ZERO;
        VecDelta delta = codec.tryEncode(target);
        Vec3 base = delta != null ? codec.decode(qdx, qdy, qdz) : target;
        codec.setBase(base);
        this.x = base.x;
        this.y = base.y;
        this.z = base.z;
        return delta;
    }
}
