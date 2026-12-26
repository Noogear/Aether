package com.aether.engine.scene;

import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.scene.SceneViewerState.ViewerEntry;
import io.netty.util.concurrent.FastThreadLocal;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.VecDelta;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Single-writer dual-baseline distance-tiered movement LOD coordinator for {@link ManagedScene}.
 * Keeps nearby viewers and exempt owners on the 20Hz anchor stream while accumulating quantized
 * {@link VecDeltaCodec} deltas for far viewers at {@code farIntervalTicks}, skipping baseline work
 * entirely when no far viewers exist, and publishing epoch/dirty state via volatile fields so
 * cross-thread {@link #classifyNewViewer} calls are race-free under the JMM.
 */
final class SceneMoveLodState {

    private static final int MAX_RETAINED_SCRATCH = 128;
    private static final int DIRTY_POS = 1;
    private static final int DIRTY_BODY_ROT = 2;
    private static final int DIRTY_HEAD_ROT = 4;
    private static final int DIRTY_DETACHED = 8;

    private static final FastThreadLocal<DispatchScratch> SCRATCH = new FastThreadLocal<>() {
        @Override
        protected DispatchScratch initialValue() {
            return new DispatchScratch();
        }
    };

    private static final class DispatchScratch {
        final ArrayList<ViewerEntry> near = new ArrayList<>(8);
        final ArrayList<ViewerEntry> farSynced = new ArrayList<>(16);
        final ArrayList<ViewerEntry> resyncNear = new ArrayList<>(4);
        final ArrayList<ViewerEntry> resyncFar = new ArrayList<>(4);
        boolean inUse;

        boolean tryAcquire() {
            if (inUse) return false;
            inUse = true;
            return true;
        }

        void release() {
            clearAndTrim(near);
            clearAndTrim(farSynced);
            clearAndTrim(resyncNear);
            clearAndTrim(resyncFar);
            inUse = false;
        }

        private static void clearAndTrim(ArrayList<ViewerEntry> list) {
            boolean oversized = list.size() > MAX_RETAINED_SCRATCH;
            list.clear();
            if (oversized) list.trimToSize();
        }
    }

    private final SceneMoveLod policy;
    private final @Nullable UUID ownerId;
    private final double nearRadiusSq;
    private final double farExitRadiusSq;
    private final VecDeltaCodec farCodec = new VecDeltaCodec();
    private byte farPackedYaw;
    private byte farPackedPitch;
    private byte farPackedHeadYaw;
    private int farStepsSinceFlush;
    private volatile int farDirtyBits;
    private volatile long syncedMutationEpoch;

    SceneMoveLodState(SceneMoveLod policy, @Nullable UUID ownerId, SceneAnchorState anchor) {
        this.policy = policy;
        this.ownerId = ownerId;
        this.nearRadiusSq = policy.nearRadiusSq();
        this.farExitRadiusSq = policy.farExitRadiusSq();
        syncBaseline(anchor, 0L);
    }

    boolean hasPendingFarDelta() {
        return farDirtyBits != 0;
    }

    /** Race-free cross-thread LOD tier assignment when a viewer spawns at the scene's current pose. */
    void classifyNewViewer(
            ViewerEntry entry, long currentMutationEpoch, double sceneX, double sceneZ, double px, double pz
    ) {
        if (isOwnerExempt(entry.playerId()) || distSq(sceneX, sceneZ, px, pz) <= nearRadiusSq) {
            entry.setLodTier(ViewerEntry.TIER_NEAR);
            return;
        }
        // Volatile read order mirrors syncBaseline release order (farDirtyBits=0 then syncedMutationEpoch=epoch).
        long syncedEpoch = this.syncedMutationEpoch;
        int dirty = this.farDirtyBits;
        boolean aligned = (dirty == 0) && (syncedEpoch == currentMutationEpoch);
        entry.setLodTier(aligned ? ViewerEntry.TIER_FAR_SYNCED : ViewerEntry.TIER_FAR_NEEDS_RESYNC);
    }

    /** Routes an anchor movement step across near viewers, far synced viewers, and tier transitions. */
    void dispatchMove(
            SceneDelivery delivery, SceneNodeLayout.NodeGroup group, SceneAnchorState anchor,
            long mutationEpoch, Collection<ViewerEntry> viewers, SpatialTrackAccess spatial,
            @Nullable VecDelta nearDelta, boolean bodyRotChanged, boolean headRotChanged
    ) {
        if (nearDelta == null) {
            dispatchTeleportAll(delivery, group, anchor, mutationEpoch, viewers);
            return;
        }
        if (viewers.size() == 1 && tryDispatchSoleNearMove(delivery, group, anchor, viewers, spatial, nearDelta, bodyRotChanged, headRotChanged)) {
            return;
        }
        int prevDirty = this.farDirtyBits;
        boolean baselineAligned = this.syncedMutationEpoch >= 0L;
        markMoveDirty(prevDirty, nearDelta, bodyRotChanged, headRotChanged);
        boolean flushFarNow = ++farStepsSinceFlush >= policy.farIntervalTicks();

        DispatchScratch borrowed = SCRATCH.get();
        boolean pooled = borrowed.tryAcquire();
        DispatchScratch s = pooled ? borrowed : new DispatchScratch();
        try {
            partitionViewers(viewers, spatial, anchor.x(), anchor.z(), !baselineAligned || prevDirty != 0, flushFarNow, s);
            if (!s.near.isEmpty()) delivery.broadcastAnchorMove(s.near, group, anchor, nearDelta, bodyRotChanged, headRotChanged);
            if (!s.resyncNear.isEmpty()) delivery.broadcastAbsoluteResync(s.resyncNear, group, anchor);
            if (flushFarNow) flushFarTier(delivery, group, anchor, mutationEpoch, baselineAligned, s.farSynced, s.resyncFar);
        } finally {
            if (pooled) borrowed.release();
        }
    }

    private void markMoveDirty(int prevDirty, VecDelta nearDelta, boolean bodyRotChanged, boolean headRotChanged) {
        int nextDirty = prevDirty;
        if (nearDelta != VecDelta.ZERO) nextDirty |= DIRTY_POS;
        if (bodyRotChanged) nextDirty |= DIRTY_BODY_ROT;
        if (headRotChanged) nextDirty |= DIRTY_HEAD_ROT;
        this.farDirtyBits = nextDirty;
    }

    /** Flushes buffered far-tier deltas when a moving scene comes to rest (called on stationary settle). */
    void flushPendingFarNow(
            SceneDelivery delivery, SceneNodeLayout.NodeGroup group, SceneAnchorState anchor,
            long mutationEpoch, Collection<ViewerEntry> viewers, SpatialTrackAccess spatial
    ) {
        if (farDirtyBits == 0 || viewers.isEmpty()) return;
        boolean baselineAligned = this.syncedMutationEpoch >= 0L;
        DispatchScratch borrowed = SCRATCH.get();
        boolean pooled = borrowed.tryAcquire();
        DispatchScratch s = pooled ? borrowed : new DispatchScratch();
        try {
            partitionViewers(viewers, spatial, anchor.x(), anchor.z(), true, true, s);
            if (!s.resyncNear.isEmpty()) delivery.broadcastAbsoluteResync(s.resyncNear, group, anchor);
            flushFarTier(delivery, group, anchor, mutationEpoch, baselineAligned, s.farSynced, s.resyncFar);
        } finally {
            if (pooled) borrowed.release();
        }
    }

    /** Routes an independent head rotation immediately to near viewers and defers far viewers to far cadence. */
    void dispatchHeadOnly(
            SceneDelivery delivery, SceneNodeLayout.NodeGroup group, SceneAnchorState anchor,
            long mutationEpoch, Collection<ViewerEntry> viewers, SpatialTrackAccess spatial, float nextHeadYaw
    ) {
        if (viewers.size() == 1 && tryDispatchSoleNearHead(delivery, group, anchor, viewers, spatial, nextHeadYaw)) {
            return;
        }
        int prevDirty = this.farDirtyBits;
        boolean baselineAligned = this.syncedMutationEpoch >= 0L;
        this.farDirtyBits = prevDirty | DIRTY_HEAD_ROT;
        boolean flushFarNow = ++farStepsSinceFlush >= policy.farIntervalTicks();

        DispatchScratch borrowed = SCRATCH.get();
        boolean pooled = borrowed.tryAcquire();
        DispatchScratch s = pooled ? borrowed : new DispatchScratch();
        try {
            partitionViewers(viewers, spatial, anchor.x(), anchor.z(), !baselineAligned || prevDirty != 0, flushFarNow, s);
            if (!s.near.isEmpty()) delivery.broadcastHead(s.near, group, nextHeadYaw);
            if (!s.resyncNear.isEmpty()) delivery.broadcastAbsoluteResync(s.resyncNear, group, anchor);
            if (flushFarNow) flushFarTier(delivery, group, anchor, mutationEpoch, baselineAligned, s.farSynced, s.resyncFar);
        } finally {
            if (pooled) borrowed.release();
        }
    }

    /** Routes a detached-node step to near viewers using thread-local scratch (zero list allocation). */
    void dispatchDetachedMove(
            SceneDelivery delivery, Collection<ViewerEntry> viewers, SpatialTrackAccess spatial,
            double sx, double sz, Packet<? super ClientGamePacketListener> packet
    ) {
        if (viewers.size() == 1) {
            var it = viewers.iterator();
            if (!it.hasNext()) return;
            ViewerEntry sole = it.next();
            if (sole.isReady() && isNearViewer(sole, sole.lodTier(), sx, sz, spatial)) {
                delivery.broadcastSingle(viewers, packet, false);
                return;
            }
            this.farDirtyBits |= DIRTY_DETACHED;
            return;
        }
        this.farDirtyBits |= DIRTY_DETACHED;
        DispatchScratch borrowed = SCRATCH.get();
        boolean pooled = borrowed.tryAcquire();
        List<ViewerEntry> near = pooled ? borrowed.near : new ArrayList<>(Math.min(8, viewers.size()));
        try {
            for (ViewerEntry v : viewers) {
                if (v.isReady() && isNearViewer(v, v.lodTier(), sx, sz, spatial)) near.add(v);
            }
            if (!near.isEmpty()) delivery.broadcastSingle(near, packet, false);
        } finally {
            if (pooled) borrowed.release();
        }
    }

    private boolean tryDispatchSoleNearMove(
            SceneDelivery delivery, SceneNodeLayout.NodeGroup group, SceneAnchorState anchor,
            Collection<ViewerEntry> viewers, SpatialTrackAccess spatial,
            VecDelta nearDelta, boolean bodyRotChanged, boolean headRotChanged
    ) {
        var it = viewers.iterator();
        if (!it.hasNext()) return true;
        ViewerEntry sole = it.next();
        if (!sole.isReady()) {
            invalidateFarBaseline();
            return true;
        }
        int prevTier = sole.lodTier();
        if (!isNearViewer(sole, prevTier, anchor.x(), anchor.z(), spatial)) return false;
        sole.setLodTier(ViewerEntry.TIER_NEAR);
        if (prevTier != ViewerEntry.TIER_NEAR && (this.farDirtyBits != 0 || this.syncedMutationEpoch < 0L)) {
            delivery.broadcastAbsoluteResync(viewers, group, anchor);
        } else {
            delivery.broadcastAnchorMove(viewers, group, anchor, nearDelta, bodyRotChanged, headRotChanged);
        }
        invalidateFarBaseline();
        return true;
    }

    private boolean tryDispatchSoleNearHead(
            SceneDelivery delivery, SceneNodeLayout.NodeGroup group, SceneAnchorState anchor,
            Collection<ViewerEntry> viewers, SpatialTrackAccess spatial, float nextHeadYaw
    ) {
        var it = viewers.iterator();
        if (!it.hasNext()) return true;
        ViewerEntry sole = it.next();
        if (!sole.isReady()) {
            invalidateFarBaseline();
            return true;
        }
        int prevTier = sole.lodTier();
        if (!isNearViewer(sole, prevTier, anchor.x(), anchor.z(), spatial)) return false;
        sole.setLodTier(ViewerEntry.TIER_NEAR);
        if (prevTier != ViewerEntry.TIER_NEAR && (this.farDirtyBits != 0 || this.syncedMutationEpoch < 0L)) {
            delivery.broadcastAbsoluteResync(viewers, group, anchor);
        } else {
            delivery.broadcastHead(viewers, group, nextHeadYaw);
        }
        invalidateFarBaseline();
        return true;
    }

    private void dispatchTeleportAll(
            SceneDelivery delivery, SceneNodeLayout.NodeGroup group, SceneAnchorState anchor,
            long mutationEpoch, Collection<ViewerEntry> viewers
    ) {
        boolean flushDetached = (this.farDirtyBits & DIRTY_DETACHED) != 0;
        syncBaseline(anchor, mutationEpoch);
        delivery.broadcastAnchorMove(viewers, group, anchor, null, true, true);
        if (flushDetached) delivery.broadcastDetachedResync(viewers, group);
        for (ViewerEntry entry : viewers) {
            if (entry.lodTier() == ViewerEntry.TIER_FAR_NEEDS_RESYNC) {
                entry.setLodTier(ViewerEntry.TIER_FAR_SYNCED);
            }
        }
    }

    private void partitionViewers(
            Collection<ViewerEntry> viewers, SpatialTrackAccess spatial,
            double sx, double sz, boolean resyncRequiredOnTransition, boolean flushFarNow, DispatchScratch s
    ) {
        for (ViewerEntry v : viewers) {
            if (!v.isReady()) continue;
            int prevTier = v.lodTier();
            boolean wantNear = isNearViewer(v, prevTier, sx, sz, spatial);
            if (wantNear) {
                v.setLodTier(ViewerEntry.TIER_NEAR);
                if (prevTier == ViewerEntry.TIER_NEAR || !resyncRequiredOnTransition) s.near.add(v);
                else s.resyncNear.add(v);
            } else {
                routeFarViewer(v, prevTier, resyncRequiredOnTransition, flushFarNow, s);
            }
        }
    }

    private static void routeFarViewer(
            ViewerEntry v, int prevTier, boolean resyncRequiredOnTransition, boolean flushFarNow, DispatchScratch s
    ) {
        int nextTier = prevTier;
        if (prevTier == ViewerEntry.TIER_NEAR) {
            nextTier = resyncRequiredOnTransition ? ViewerEntry.TIER_FAR_NEEDS_RESYNC : ViewerEntry.TIER_FAR_SYNCED;
            v.setLodTier(nextTier);
        }
        if (!flushFarNow) return;
        if (nextTier == ViewerEntry.TIER_FAR_NEEDS_RESYNC) s.resyncFar.add(v);
        else s.farSynced.add(v);
    }

    private void flushFarTier(
            SceneDelivery delivery, SceneNodeLayout.NodeGroup group, SceneAnchorState anchor,
            long mutationEpoch, boolean baselineAligned, List<ViewerEntry> farSynced, List<ViewerEntry> resyncFar
    ) {
        if (farSynced.isEmpty() && resyncFar.isEmpty()) {
            invalidateFarBaseline();
            return;
        }
        if (!baselineAligned && !farSynced.isEmpty()) {
            resyncFar.addAll(farSynced);
            farSynced.clear();
        }
        int dirty = this.farDirtyBits;
        boolean flushDetached = (dirty & DIRTY_DETACHED) != 0;
        VecDelta farDelta = farSynced.isEmpty() ? VecDelta.ZERO : computeFarDelta(dirty, anchor.x(), anchor.y(), anchor.z());
        boolean farBodyChanged = Mth.packDegrees(anchor.yaw()) != farPackedYaw
                || Mth.packDegrees(anchor.pitch()) != farPackedPitch;
        boolean farHeadChanged = Mth.packDegrees(anchor.headYaw()) != farPackedHeadYaw;
        syncBaseline(anchor, mutationEpoch);
        dispatchFarBuckets(delivery, group, anchor, farSynced, resyncFar, farDelta, farBodyChanged, farHeadChanged, flushDetached);
    }

    private static void dispatchFarBuckets(
            SceneDelivery delivery, SceneNodeLayout.NodeGroup group, SceneAnchorState anchor,
            List<ViewerEntry> farSynced, List<ViewerEntry> resyncFar,
            @Nullable VecDelta farDelta, boolean farBodyChanged, boolean farHeadChanged, boolean flushDetached
    ) {
        if (farDelta == null) {
            if (!resyncFar.isEmpty()) {
                farSynced.addAll(resyncFar);
                markFarSynced(resyncFar);
            }
            if (!farSynced.isEmpty()) {
                delivery.broadcastAnchorMove(farSynced, group, anchor, null, true, true);
                if (flushDetached) delivery.broadcastDetachedResync(farSynced, group);
            }
            return;
        }
        if (!farSynced.isEmpty()) {
            if (farDelta != VecDelta.ZERO || farBodyChanged || farHeadChanged) {
                delivery.broadcastAnchorMove(farSynced, group, anchor, farDelta, farBodyChanged, farHeadChanged);
            }
            if (flushDetached) delivery.broadcastDetachedResync(farSynced, group);
        }
        if (!resyncFar.isEmpty()) {
            delivery.broadcastAbsoluteResync(resyncFar, group, anchor);
            markFarSynced(resyncFar);
        }
    }

    private @Nullable VecDelta computeFarDelta(int dirtyBits, double sx, double sy, double sz) {
        if ((dirtyBits & DIRTY_POS) == 0) return VecDelta.ZERO;
        Vec3 target = new Vec3(sx, sy, sz);
        long qdx = farCodec.encodeX(target);
        long qdy = farCodec.encodeY(target);
        long qdz = farCodec.encodeZ(target);
        if (qdx == 0L && qdy == 0L && qdz == 0L) return VecDelta.ZERO;
        return farCodec.tryEncode(target);
    }

    private void syncBaseline(SceneAnchorState anchor, long mutationEpoch) {
        farCodec.setBase(new Vec3(anchor.x(), anchor.y(), anchor.z()));
        farPackedYaw = Mth.packDegrees(anchor.yaw());
        farPackedPitch = Mth.packDegrees(anchor.pitch());
        farPackedHeadYaw = Mth.packDegrees(anchor.headYaw());
        farStepsSinceFlush = 0;
        this.farDirtyBits = 0;
        this.syncedMutationEpoch = mutationEpoch;
    }

    private void invalidateFarBaseline() {
        farStepsSinceFlush = 0;
        this.syncedMutationEpoch = -1L;
        this.farDirtyBits = 0;
    }

    private boolean isNearViewer(ViewerEntry entry, int currentTier, double sx, double sz, SpatialTrackAccess spatial) {
        if (isOwnerExempt(entry.playerId())) return true;
        double px = spatial.resolveX(entry.playerId(), entry.player());
        double pz = spatial.resolveZ(entry.playerId(), entry.player());
        if (Double.isNaN(px) || Double.isNaN(pz)) return currentTier == ViewerEntry.TIER_NEAR;
        double limitSq = currentTier == ViewerEntry.TIER_NEAR ? farExitRadiusSq : nearRadiusSq;
        return distSq(sx, sz, px, pz) <= limitSq;
    }

    private boolean isOwnerExempt(UUID viewerId) {
        return policy.exemptOwner() && ownerId != null && ownerId.equals(viewerId);
    }

    private static void markFarSynced(List<ViewerEntry> viewers) {
        for (int i = 0, n = viewers.size(); i < n; i++) {
            viewers.get(i).setLodTier(ViewerEntry.TIER_FAR_SYNCED);
        }
    }

    private static double distSq(double ax, double az, double bx, double bz) {
        double dx = ax - bx;
        double dz = az - bz;
        return dx * dx + dz * dz;
    }
}
