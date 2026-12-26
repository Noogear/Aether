package com.aether.engine.scene;

import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.internal.ParticleAccess;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.particle.ParticleBudget;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.scene.SceneViewerState.ViewerEntry;
import io.netty.util.concurrent.FastThreadLocal;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.VecDelta;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Package-private packet delivery seam isolating {@link Connection} resolution, play-state guards,
 * scene movement/resync dispatch, thread-local budgeted particle emission, localized vs shared
 * pre-encoded broadcasts, and frame flush coalescing from scene state logic.
 */
abstract class SceneDelivery {

    private static final int MAX_RETAINED_VIEWER_SCRATCH = 128;

    private static final FastThreadLocal<ViewerScratch> VIEWER_SCRATCH = new FastThreadLocal<>() {
        @Override
        protected ViewerScratch initialValue() {
            return new ViewerScratch();
        }
    };

    private static final class ViewerScratch {
        final ArrayList<ViewerEntry> list = new ArrayList<>(16);
        boolean inUse;

        boolean tryAcquire() {
            if (inUse) return false;
            inUse = true;
            return true;
        }

        void release() {
            boolean oversized = list.size() > MAX_RETAINED_VIEWER_SCRATCH;
            list.clear();
            if (oversized) list.trimToSize();
            inUse = false;
        }
    }

    abstract @Nullable Object resolveReady(Player player, @Nullable Connection hinted);

    abstract void sendSingle(Player player, Object readyConn, Packet<?> packet);

    abstract void sendBundle(Player player, Object readyConn, List<Packet<? super ClientGamePacketListener>> packets);

    abstract void broadcastSingle(
            Collection<ViewerEntry> viewers,
            Packet<? super ClientGamePacketListener> packet,
            boolean localized
    );

    abstract void broadcastBundle(
            Collection<ViewerEntry> viewers,
            List<Packet<? super ClientGamePacketListener>> packets,
            boolean localized
    );

    final void dispatchBatch(
            Collection<ViewerEntry> viewers,
            List<Packet<? super ClientGamePacketListener>> batch,
            boolean localized
    ) {
        if (batch.isEmpty() || viewers.isEmpty()) return;
        if (batch.size() == 1) broadcastSingle(viewers, batch.get(0), localized);
        else broadcastBundle(viewers, batch, localized);
    }

    final void broadcastAnchorMove(
            Collection<ViewerEntry> targets, SceneNodeLayout.NodeGroup group, SceneAnchorState anchor,
            @Nullable VecDelta delta, boolean bodyRotChanged, boolean headRotChanged
    ) {
        if (delta == VecDelta.ZERO && !bodyRotChanged) {
            broadcastHead(targets, group, anchor.headYaw());
            return;
        }
        double sx = anchor.x(), sy = anchor.y(), sz = anchor.z();
        float syaw = anchor.yaw(), spitch = anchor.pitch(), shead = anchor.headYaw();
        if (group.nodes().length() == 1 && !group.layout().isSkippedByAnchorMove(0)) {
            SceneSpec sole = group.nodes().get(0);
            if (!SceneActorCodec.hasHeadRotation(sole) || (delta != null && !headRotChanged)) {
                var step = SceneMetadataCodec.buildStepPacket(
                        group.entityIds()[0], sx, sy, sz, syaw, spitch, delta, bodyRotChanged, sole.localOffset()
                );
                broadcastSingle(targets, step, false);
                return;
            }
        }
        dispatchBatch(targets, group.layout().buildMoveBatch(
                group.entityIds(), group.nodes(), sx, sy, sz, syaw, spitch, shead, delta, bodyRotChanged, headRotChanged
        ), false);
    }

    final void broadcastHead(Collection<ViewerEntry> targets, SceneNodeLayout.NodeGroup group, float targetHeadYaw) {
        if (group.nodes().length() == 1) {
            if (!group.layout().isHidden(0) && SceneActorCodec.hasHeadRotation(group.nodes().get(0))) {
                broadcastSingle(targets, SceneMetadataCodec.buildRotateHeadPacket(group.entityIds()[0], targetHeadYaw), false);
            }
            return;
        }
        dispatchBatch(targets, group.layout().buildHeadBatch(group.entityIds(), group.nodes(), targetHeadYaw), false);
    }

    final void broadcastAbsoluteResync(
            Collection<ViewerEntry> targets, SceneNodeLayout.NodeGroup group, SceneAnchorState anchor
    ) {
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(group.nodes().length() * 2);
        group.layout().appendAbsoluteMoveResync(
                group.entityIds(), group.nodes(), anchor.x(), anchor.y(), anchor.z(),
                anchor.yaw(), anchor.pitch(), anchor.headYaw(), batch
        );
        dispatchBatch(targets, batch, false);
    }

    final void broadcastDetachedResync(Collection<ViewerEntry> targets, SceneNodeLayout.NodeGroup group) {
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(2);
        group.layout().appendDetachedResync(group.entityIds(), group.nodes(), batch);
        dispatchBatch(targets, batch, false);
    }

    /**
     * Emits a scene-scoped particle burst reusing {@link ParticleFx.ParticleSpec}'s cached options via
     * {@link ParticleAccess}, thread-local viewer scratch (0 list alloc), owner priority elevation,
     * distance culling, and unused global budget refund when no viewers qualify.
     */
    final void emitParticle(
            SpatialTrackAccess spatial,
            ParticleBudget budget,
            ParticleAccess particleAccess,
            SceneViewerState viewerState,
            @Nullable UUID ownerId,
            double px, double py, double pz,
            ParticleFx.ParticleSpec spec,
            ParticleFx.BurstStyle style
    ) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(style, "style");
        if (viewerState.isEmpty()) return;
        ParticleBudget.Priority basePriority = spec.priority();
        ParticleBudget.Priority globalPriority = resolveParticleGlobalPriority(ownerId, viewerState, basePriority);
        if (!budget.allowsPriority(globalPriority)) return;
        long bucket = budget.activeBucket();
        if (budget.reserveGlobal(globalPriority, 1, 1, bucket) == 0) return;

        ViewerScratch borrowed = VIEWER_SCRATCH.get();
        boolean pooled = borrowed.tryAcquire();
        List<ViewerEntry> eligible = pooled ? borrowed.list : new ArrayList<>(viewerState.count());
        try {
            collectEligibleParticleViewers(
                    spatial, viewerState, ownerId, px, pz, spec.viewRadius(), budget, basePriority, bucket, eligible
            );
            if (eligible.isEmpty()) {
                budget.refundGlobal(bucket, 1);
                return;
            }
            var packet = particleAccess.buildBurstPacket(
                    px, py, pz, spec, style.spreadX(), style.spreadY(), style.spreadZ(), style.speed(), style.count()
            );
            broadcastSingle(eligible, packet, false);
        } finally {
            if (pooled) borrowed.release();
        }
    }

    private static ParticleBudget.Priority resolveParticleGlobalPriority(
            @Nullable UUID ownerId, SceneViewerState viewerState, ParticleBudget.Priority base
    ) {
        if (ownerId != null && base.ordinal() < ParticleBudget.Priority.IMPORTANT.ordinal()
                && viewerState.contains(ownerId)) {
            return ParticleBudget.Priority.IMPORTANT;
        }
        return base;
    }

    private static void collectEligibleParticleViewers(
            SpatialTrackAccess spatial, SceneViewerState viewerState, @Nullable UUID ownerId,
            double px, double pz, double radius, ParticleBudget budget,
            ParticleBudget.Priority basePriority, long bucket, List<ViewerEntry> out
    ) {
        double radiusSq = radius * radius;
        for (ViewerEntry entry : viewerState.entries()) {
            if (!entry.isReady()) continue;
            UUID pid = entry.playerId();
            double vx = spatial.resolveX(pid, entry.player());
            double vz = spatial.resolveZ(pid, entry.player());
            if (!Double.isNaN(vx) && !Double.isNaN(vz)) {
                double dx = vx - px;
                double dz = vz - pz;
                if (dx * dx + dz * dz > radiusSq) continue;
            }
            ParticleBudget.Priority effective = (ownerId != null && ownerId.equals(pid)
                    && basePriority.ordinal() < ParticleBudget.Priority.IMPORTANT.ordinal())
                    ? ParticleBudget.Priority.IMPORTANT : basePriority;
            if (budget.tryReserveViewer(pid, effective, 1, bucket)) out.add(entry);
        }
    }

    abstract void runInFrame(Runnable work);

    static final class Native extends SceneDelivery {
        private final PacketTransport transport;
        private final NativePacketAccess packets;

        Native(PacketTransport transport, NativePacketAccess packets) {
            this.transport = transport;
            this.packets = packets;
        }

        @Override
        @Nullable Object resolveReady(Player player, @Nullable Connection hinted) {
            Connection conn = hinted != null ? hinted : packets.resolveConnection(player);
            return packets.isPlayReady(conn) ? conn : null;
        }

        @Override
        void sendSingle(Player player, Object readyConn, Packet<?> packet) {
            packets.writePacket((Connection) readyConn, packet);
        }

        @Override
        void sendBundle(Player player, Object readyConn, List<Packet<? super ClientGamePacketListener>> batch) {
            packets.sendAtomicBundle((Connection) readyConn, batch);
        }

        @Override
        void broadcastSingle(
                Collection<ViewerEntry> viewers,
                Packet<? super ClientGamePacketListener> packet,
                boolean localized
        ) {
            int size = viewers.size();
            if (size == 0) return;
            if (size == 1) {
                var it = viewers.iterator();
                if (!it.hasNext()) return;
                ViewerEntry sole = it.next();
                if (!sole.isReady()) return;
                Connection conn = (Connection) sole.connection();
                if (packets.isPlayReady(conn)) packets.writePacket(conn, packet);
                return;
            }
            List<Connection> targets = packets.borrowConnectionScratch();
            try {
                fillConnections(viewers, targets);
                if (targets.isEmpty()) return;
                if (localized) packets.broadcastLocalizedPacket(targets, packet);
                else packets.broadcastPacket(targets, packet);
            } finally {
                packets.releaseConnectionScratch(targets);
            }
        }

        @Override
        void broadcastBundle(
                Collection<ViewerEntry> viewers,
                List<Packet<? super ClientGamePacketListener>> batch,
                boolean localized
        ) {
            int size = viewers.size();
            if (size == 1) {
                var it = viewers.iterator();
                if (!it.hasNext()) return;
                ViewerEntry sole = it.next();
                if (!sole.isReady()) return;
                Connection conn = (Connection) sole.connection();
                if (packets.isPlayReady(conn)) packets.sendAtomicBundle(conn, batch);
                return;
            }
            if (size == 0) return;
            List<Connection> targets = packets.borrowConnectionScratch();
            try {
                fillConnections(viewers, targets);
                if (targets.isEmpty()) return;
                if (localized) packets.broadcastLocalizedBundle(targets, batch);
                else packets.broadcastAtomicBundle(targets, batch);
            } finally {
                packets.releaseConnectionScratch(targets);
            }
        }

        @Override
        void runInFrame(Runnable work) {
            transport.runInFrame(work);
        }

        private void fillConnections(Collection<ViewerEntry> viewers, List<Connection> out) {
            for (ViewerEntry entry : viewers) {
                if (!entry.isReady()) continue;
                Connection conn = (Connection) entry.connection();
                if (packets.isPlayReady(conn)) out.add(conn);
            }
        }
    }
}
