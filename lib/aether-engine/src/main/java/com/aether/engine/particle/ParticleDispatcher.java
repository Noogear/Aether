package com.aether.engine.particle;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.internal.SpatialTrackAccess;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Package-private particle delivery coordinator backed by {@link SpatialTrackAccess} for lock-free
 * off-main viewer discovery, optional per-viewer filtering, shard-offloaded execution, and 3-tier LOD.
 */
final class ParticleDispatcher {

    private static final class LodBuckets {
        @Nullable List<Connection> mid;
        @Nullable List<Connection> far;

        void addMid(Connection conn) {
            if (mid == null) mid = new ArrayList<>(4);
            mid.add(conn);
        }

        void addFar(Connection conn) {
            if (far == null) far = new ArrayList<>(4);
            far.add(conn);
        }
    }

    private ParticleDispatcher() {}

    static void dispatchOnShard(NativePacketAccess packets, double cx, double cz, Runnable task) {
        if (packets.isOnEngineShard()) {
            task.run();
            return;
        }
        long routeKey = PackedPos.packChunkFromBlock((int) Math.floor(cx), (int) Math.floor(cz));
        packets.executeOnShard(routeKey, task);
    }

    static int emitBurst(
            NativePacketAccess packets, SpatialTrackAccess spatial,
            UUID worldId, double x, double y, double z,
            ParticleOptions options, double viewRadius, ParticleFx.BurstStyle style,
            @Nullable Predicate<Player> viewerFilter
    ) {
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            fillNearby(packets, spatial, worldId, x, y, z, viewRadius, viewerFilter, targets);
            if (targets.isEmpty()) return 0;
            packets.broadcastPacket(targets, ParticleFx.buildBurstPacket(x, y, z, options, viewRadius > 32.0D, style));
            return targets.size();
        } finally {
            packets.releaseConnectionScratch(targets);
        }
    }

    static int emitBatch(
            NativePacketAccess packets, SpatialTrackAccess spatial,
            UUID worldId, double cx, double cy, double cz, double radius,
            @Nullable Predicate<Player> viewerFilter,
            Supplier<List<Packet<? super ClientGamePacketListener>>> batchBuilder
    ) {
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            fillNearby(packets, spatial, worldId, cx, cy, cz, radius, viewerFilter, targets);
            if (targets.isEmpty()) return 0;
            packets.broadcastPacketBatch(targets, batchBuilder.get());
            return targets.size();
        } finally {
            packets.releaseConnectionScratch(targets);
        }
    }

    static int emitWithLod(
            NativePacketAccess packets, SpatialTrackAccess spatial,
            UUID worldId, double cx, double cy, double cz,
            double effectiveRadius, int fullPoints, ParticleFx.LodPolicy lod,
            @Nullable Predicate<Player> viewerFilter,
            IntFunction<List<Packet<? super ClientGamePacketListener>>> batchForPoints
    ) {
        List<Connection> near = packets.borrowConnectionScratch();
        try {
            LodBuckets extra = collectLodBuckets(
                    packets, spatial, worldId, cx, cy, cz, effectiveRadius, lod, viewerFilter, near
            );
            int total = near.size() + sizeOf(extra.mid) + sizeOf(extra.far);
            if (total == 0) return 0;
            dispatchLodTiers(packets, near, extra, fullPoints, lod, batchForPoints);
            return total;
        } finally {
            packets.releaseConnectionScratch(near);
        }
    }

    static void fillNearby(
            NativePacketAccess packets, SpatialTrackAccess spatial,
            UUID worldId, double x, double y, double z, double radius,
            @Nullable Predicate<Player> viewerFilter, List<Connection> out
    ) {
        spatial.forEachTrackedIn3DRadius(worldId, x, y, z, radius, (pid, player, hinted, distSq) -> {
            if (!acceptsViewer(player, viewerFilter)) return;
            Connection conn = resolveReady(packets, player, hinted);
            if (conn != null) out.add(conn);
        });
    }

    private static LodBuckets collectLodBuckets(
            NativePacketAccess packets, SpatialTrackAccess spatial,
            UUID worldId, double cx, double cy, double cz,
            double effectiveRadius, ParticleFx.LodPolicy lod,
            @Nullable Predicate<Player> viewerFilter, List<Connection> near
    ) {
        double nearSq = lod.nearRadiusSq();
        double midSq = lod.midRadiusSq();
        LodBuckets extra = new LodBuckets();
        spatial.forEachTrackedIn3DRadius(worldId, cx, cy, cz, effectiveRadius, (pid, player, hinted, distSq) -> {
            if (!acceptsViewer(player, viewerFilter)) return;
            Connection conn = resolveReady(packets, player, hinted);
            if (conn == null) return;
            if (distSq <= nearSq) near.add(conn);
            else if (distSq <= midSq) extra.addMid(conn);
            else extra.addFar(conn);
        });
        return extra;
    }

    private static void dispatchLodTiers(
            NativePacketAccess packets, List<Connection> near, LodBuckets extra,
            int fullPoints, ParticleFx.LodPolicy lod,
            IntFunction<List<Packet<? super ClientGamePacketListener>>> batchForPoints
    ) {
        int nearPoints = Math.max(lod.minPoints(), fullPoints);
        int midPoints = lod.midPoints(fullPoints);
        int farPoints = lod.farPoints(fullPoints);

        List<Packet<? super ClientGamePacketListener>> nearBatch =
                sendTier(packets, near, nearPoints, null, -1, batchForPoints);
        List<Packet<? super ClientGamePacketListener>> midBatch =
                sendTier(packets, extra.mid, midPoints, nearBatch, nearPoints, batchForPoints);
        List<Packet<? super ClientGamePacketListener>> prevBatch = midBatch != null ? midBatch : nearBatch;
        int prevPoints = midBatch != null ? midPoints : nearPoints;
        sendTier(packets, extra.far, farPoints, prevBatch, prevPoints, batchForPoints);
    }

    private static @Nullable List<Packet<? super ClientGamePacketListener>> sendTier(
            NativePacketAccess packets,
            @Nullable List<Connection> bucket,
            int tierPoints,
            @Nullable List<Packet<? super ClientGamePacketListener>> reusableBatch,
            int reusablePoints,
            IntFunction<List<Packet<? super ClientGamePacketListener>>> batchForPoints
    ) {
        if (bucket == null || bucket.isEmpty()) return null;
        List<Packet<? super ClientGamePacketListener>> batch = (reusableBatch != null && tierPoints == reusablePoints)
                ? reusableBatch : batchForPoints.apply(tierPoints);
        packets.broadcastPacketBatch(bucket, batch);
        return batch;
    }

    private static boolean acceptsViewer(@Nullable Player player, @Nullable Predicate<Player> filter) {
        return filter == null || (player != null && filter.test(player));
    }

    private static @Nullable Connection resolveReady(
            NativePacketAccess packets, @Nullable Player player, @Nullable Connection hinted
    ) {
        Connection conn = hinted != null ? hinted : (player != null ? packets.resolveConnection(player) : null);
        return packets.isPlayReady(conn) ? conn : null;
    }

    private static int sizeOf(@Nullable List<Connection> list) {
        return list != null ? list.size() : 0;
    }
}
