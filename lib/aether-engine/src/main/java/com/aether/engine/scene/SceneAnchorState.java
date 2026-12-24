package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Package-private anchor pose, quantized {@link VecDeltaCodec} delta tracker, and chunk-key state
 * for {@link ManagedScene}. Uses a single-writer SeqLock ({@code poseSeq}) so cross-thread spawn
 * reads capture tear-free {@link PoseSnapshot} tuples without allocating on 20Hz anchor updates.
 */
@ThreadSafe
final class SceneAnchorState {

    record PoseSnapshot(double x, double y, double z, float yaw, float pitch, float headYaw) {}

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

    private static final MoveStep NOOP_STEP = new MoveStep(VecDelta.ZERO, false, false, 0L, 0L);

    private final VecDeltaCodec codec = new VecDeltaCodec();
    private final AtomicLong poseSeq = new AtomicLong(2L);
    private volatile double x;
    private volatile double y;
    private volatile double z;
    private volatile float yaw;
    private volatile float pitch;
    private volatile float headYaw;
    private byte packedYaw;
    private byte packedPitch;
    private byte packedHeadYaw;
    private long baseQx;
    private long baseQy;
    private long baseQz;
    private volatile long chunkKey;

    SceneAnchorState(double x, double y, double z, float yaw, float pitch) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.yaw = yaw;
        this.pitch = pitch;
        this.headYaw = yaw;
        this.packedYaw = Mth.packDegrees(yaw);
        this.packedPitch = Mth.packDegrees(pitch);
        this.packedHeadYaw = this.packedYaw;
        this.codec.setBase(new Vec3(x, y, z));
        this.baseQx = Mth.lfloor(x * 4096.0);
        this.baseQy = Mth.lfloor(y * 4096.0);
        this.baseQz = Mth.lfloor(z * 4096.0);
        this.chunkKey = PackedPos.packChunkFromBlock((int) Math.floor(x), (int) Math.floor(z));
    }

    double x() { return x; }
    double y() { return y; }
    double z() { return z; }
    float yaw() { return yaw; }
    float pitch() { return pitch; }
    float headYaw() { return headYaw; }
    long chunkKey() { return chunkKey; }

    /** Reads a tear-free 6-field pose snapshot across threads via the SeqLock protocol. */
    PoseSnapshot snapshot() {
        for (int attempt = 0; attempt < 8; attempt++) {
            long s1 = poseSeq.getAcquire();
            if ((s1 & 1L) != 0L) {
                Thread.onSpinWait();
                continue;
            }
            double rx = this.x, ry = this.y, rz = this.z;
            float ryaw = this.yaw, rpitch = this.pitch, rhead = this.headYaw;
            VarHandle.loadLoadFence();
            if (poseSeq.getAcquire() == s1) {
                return new PoseSnapshot(rx, ry, rz, ryaw, rpitch, rhead);
            }
        }
        return new PoseSnapshot(this.x, this.y, this.z, this.yaw, this.pitch, this.headYaw);
    }

    /** Advances anchor position and rotations, returning the quantized delta and chunk transition. */
    MoveStep advance(double nextX, double nextY, double nextZ, float nextYaw, float nextPitch, float nextHeadYaw) {
        byte nextPy = Mth.packDegrees(nextYaw);
        byte nextPp = Mth.packDegrees(nextPitch);
        byte nextPh = Mth.packDegrees(nextHeadYaw);
        boolean bodyRotChanged = nextPy != this.packedYaw || nextPp != this.packedPitch;
        boolean headRotChanged = nextPh != this.packedHeadYaw;
        if (nextX == this.x && nextY == this.y && nextZ == this.z && !bodyRotChanged && !headRotChanged) {
            return NOOP_STEP;
        }

        long base = poseSeq.getPlain();
        poseSeq.setOpaque(base + 1L);
        VarHandle.storeStoreFence();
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
        poseSeq.setRelease(base + 2L);
        return new MoveStep(delta, bodyRotChanged, headRotChanged, prevChunk, nextChunk);
    }

    /** Updates head yaw independently; returns {@code true} when the packed protocol angle changed. */
    boolean advanceHeadYaw(float nextHeadYaw) {
        byte nextPh = Mth.packDegrees(nextHeadYaw);
        boolean changed = nextPh != this.packedHeadYaw;
        if (!changed && Float.compare(nextHeadYaw, this.headYaw) == 0) return false;
        long base = poseSeq.getPlain();
        poseSeq.setOpaque(base + 1L);
        VarHandle.storeStoreFence();
        this.headYaw = nextHeadYaw;
        this.packedHeadYaw = nextPh;
        poseSeq.setRelease(base + 2L);
        return changed;
    }

    private @Nullable VecDelta advancePosition(double nextX, double nextY, double nextZ) {
        if (nextX == this.x && nextY == this.y && nextZ == this.z) return VecDelta.ZERO;
        long qx = Mth.lfloor(nextX * 4096.0), qy = Mth.lfloor(nextY * 4096.0), qz = Mth.lfloor(nextZ * 4096.0);
        if (qx == baseQx && qy == baseQy && qz == baseQz) return VecDelta.ZERO;
        Vec3 target = new Vec3(nextX, nextY, nextZ);
        long qdx = codec.encodeX(target);
        long qdy = codec.encodeY(target);
        long qdz = codec.encodeZ(target);
        if (qdx == 0L && qdy == 0L && qdz == 0L) {
            baseQx = qx;
            baseQy = qy;
            baseQz = qz;
            return VecDelta.ZERO;
        }
        VecDelta delta = codec.tryEncode(target);
        Vec3 base = delta != null ? codec.decode(qdx, qdy, qdz) : target;
        codec.setBase(base);
        this.baseQx = Mth.lfloor(base.x * 4096.0);
        this.baseQy = Mth.lfloor(base.y * 4096.0);
        this.baseQz = Mth.lfloor(base.z * 4096.0);
        this.x = base.x;
        this.y = base.y;
        this.z = base.z;
        return delta;
    }
}
