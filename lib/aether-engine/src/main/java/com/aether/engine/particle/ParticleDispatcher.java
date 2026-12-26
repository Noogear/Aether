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

/**
 * Package-private particle delivery coordinator backed by {@link SpatialTrackAccess} and
 * {@link ParticleBudget} for lock-free off-main viewer discovery, global and per-viewer rate
 * budgeting with unused global refund, shard-offloaded execution, and 3-tier distance LOD.
 */
final class ParticleDispatcher {

    /** Immutable shared engine capabilities bundled once per {@link ParticleFx} instance. */
    record Env(NativePacketAccess packets, SpatialTrackAccess spatial, ParticleBudget budget) {}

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

    private record LodCounts(int near, int mid, int far) {}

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
            Env env, ParticleBudget.Priority priority,
            UUID worldId, double x, double y, double z,
            ParticleOptions options, double viewRadius, ParticleFx.BurstStyle style,
            @Nullable Predicate<Player> viewerFilter
    ) {
        ParticleBudget budget = env.budget();
        if (!budget.allowsPriority(priority)) return 0;
        long bucket = budget.activeBucket();
        if (budget.reserveGlobal(priority, 1, 1, bucket) == 0) return 0;
        NativePacketAccess packets = env.packets();
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            fillNearby(env, priority, 1, bucket, worldId, x, y, z, viewRadius, viewerFilter, targets);
            if (targets.isEmpty()) {
                budget.refundGlobal(bucket, 1);
                return 0;
            }
            packets.broadcastPacket(targets, ParticleFx.buildBurstPacket(x, y, z, options, viewRadius > 32.0D, style));
            return targets.size();
        } finally {
            packets.releaseConnectionScratch(targets);
        }
    }

    static int emitBatch(
            Env env, ParticleBudget.Priority priority,
            UUID worldId, double cx, double cy, double cz, double radius,
            int fullPoints, int minPoints,
            @Nullable Predicate<Player> viewerFilter,
            IntFunction<List<Packet<? super ClientGamePacketListener>>> batchForPoints
    ) {
        ParticleBudget budget = env.budget();
        if (!budget.allowsPriority(priority)) return 0;
        long bucket = budget.activeBucket();
        int granted = budget.reserveGlobal(priority, fullPoints, Math.min(minPoints, fullPoints), bucket);
        if (granted == 0) return 0;
        NativePacketAccess packets = env.packets();
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            fillNearby(env, priority, granted, bucket, worldId, cx, cy, cz, radius, viewerFilter, targets);
            if (targets.isEmpty()) {
                budget.refundGlobal(bucket, granted);
                return 0;
            }
            packets.broadcastPacketBatch(targets, batchForPoints.apply(granted));
            return targets.size();
        } finally {
            packets.releaseConnectionScratch(targets);
        }
    }

    static int emitWithLod(
            Env env, ParticleBudget.Priority priority,
            UUID worldId, double cx, double cy, double cz,
            double effectiveRadius, int fullPoints, ParticleFx.LodPolicy lod,
            @Nullable Predicate<Player> viewerFilter,
            IntFunction<List<Packet<? super ClientGamePacketListener>>> batchForPoints
    ) {
        ParticleBudget budget = env.budget();
        if (!budget.allowsPriority(priority)) return 0;
        long bucket = budget.activeBucket();
        int minFloor = Math.min(lod.minPoints(), fullPoints);
        int granted = budget.reserveGlobal(priority, fullPoints, minFloor, bucket);
        if (granted == 0) return 0;
        LodCounts counts = resolveLodCounts(granted, lod);
        NativePacketAccess packets = env.packets();
        List<Connection> near = packets.borrowConnectionScratch();
        try {
            LodBuckets extra = collectLodBuckets(
                    env, priority, counts, bucket, worldId, cx, cy, cz, effectiveRadius, lod, viewerFilter, near
            );
            int total = near.size() + sizeOf(extra.mid) + sizeOf(extra.far);
            if (total == 0) {
                budget.refundGlobal(bucket, granted);
                return 0;
            }
            refundUnusedLodGlobal(budget, bucket, granted, near, extra, counts);
            dispatchLodTiers(packets, near, extra, counts, batchForPoints);
            return total;
        } finally {
            packets.releaseConnectionScratch(near);
        }
    }

    static void fillNearby(
            Env env, ParticleBudget.Priority priority, int packetCost, long bucket,
            UUID worldId, double x, double y, double z, double radius,
            @Nullable Predicate<Player> viewerFilter, List<Connection> out
    ) {
        NativePacketAccess packets = env.packets();
        ParticleBudget budget = env.budget();
        env.spatial().forEachTrackedIn3DRadius(worldId, x, y, z, radius, (pid, player, hinted, distSq) -> {
            if (!acceptsViewer(player, viewerFilter)) return;
            Connection conn = resolveReady(packets, player, hinted);
            if (conn != null && budget.tryReserveViewer(pid, priority, packetCost, bucket)) {
                out.add(conn);
            }
        });
    }

    private static void refundUnusedLodGlobal(
            ParticleBudget budget, long bucket, int granted,
            List<Connection> near, LodBuckets extra, LodCounts counts
    ) {
        if (!near.isEmpty()) return;
        int maxSent = sizeOf(extra.mid) > 0 ? counts.mid() : counts.far();
        if (maxSent < granted) budget.refundGlobal(bucket, granted - maxSent);
    }

    private static LodCounts resolveLodCounts(int granted, ParticleFx.LodPolicy lod) {
        int near = granted;
        int mid = Math.min(near, lod.midPoints(granted));
        int far = Math.min(mid, lod.farPoints(granted));
        return new LodCounts(near, mid, far);
    }

    private static LodBuckets collectLodBuckets(
            Env env, ParticleBudget.Priority priority, LodCounts counts, long bucket,
            UUID worldId, double cx, double cy, double cz,
            double effectiveRadius, ParticleFx.LodPolicy lod,
            @Nullable Predicate<Player> viewerFilter, List<Connection> near
    ) {
        double nearSq = lod.nearRadiusSq();
        double midSq = lod.midRadiusSq();
        LodBuckets extra = new LodBuckets();
        NativePacketAccess packets = env.packets();
        ParticleBudget budget = env.budget();
        env.spatial().forEachTrackedIn3DRadius(worldId, cx, cy, cz, effectiveRadius, (pid, player, hinted, distSq) -> {
            if (!acceptsViewer(player, viewerFilter)) return;
            Connection conn = resolveReady(packets, player, hinted);
            if (conn == null) return;
            if (distSq <= nearSq) {
                if (budget.tryReserveViewer(pid, priority, counts.near(), bucket)) near.add(conn);
            } else if (distSq <= midSq) {
                if (budget.tryReserveViewer(pid, priority, counts.mid(), bucket)) extra.addMid(conn);
            } else if (budget.tryReserveViewer(pid, priority, counts.far(), bucket)) {
                extra.addFar(conn);
            }
        });
        return extra;
    }

    private static void dispatchLodTiers(
            NativePacketAccess packets, List<Connection> near, LodBuckets extra,
            LodCounts counts, IntFunction<List<Packet<? super ClientGamePacketListener>>> batchForPoints
    ) {
        List<Packet<? super ClientGamePacketListener>> nearBatch =
                sendTier(packets, near, counts.near(), null, -1, batchForPoints);
        List<Packet<? super ClientGamePacketListener>> midBatch =
                sendTier(packets, extra.mid, counts.mid(), nearBatch, counts.near(), batchForPoints);
        List<Packet<? super ClientGamePacketListener>> prevBatch = midBatch != null ? midBatch : nearBatch;
        int prevPoints = midBatch != null ? counts.mid() : counts.near();
        sendTier(packets, extra.far, counts.far(), prevBatch, prevPoints, batchForPoints);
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
