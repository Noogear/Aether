package com.aether.engine.particle;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.spatial.NearbyPlayerQuery;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * Package-private particle delivery coordinator implementing scratch-reused synchronous fan-out,
 * engine-shard offloaded emission, and 3-tier distance LOD bucketing.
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

    static int emitBurst(
            NativePacketAccess packets, World world, double x, double y, double z,
            ParticleOptions options, double viewRadius, ParticleFx.BurstStyle style
    ) {
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            fillNearby(packets, world, x, y, z, viewRadius, targets);
            if (targets.isEmpty()) return 0;
            packets.broadcastPacket(targets, ParticleFx.buildBurstPacket(x, y, z, options, viewRadius > 32.0D, style));
            return targets.size();
        } finally {
            packets.releaseConnectionScratch(targets);
        }
    }

    static int emitBatchSync(
            NativePacketAccess packets, World world, double cx, double cy, double cz, double radius,
            Supplier<List<Packet<? super ClientGamePacketListener>>> batchBuilder
    ) {
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            fillNearby(packets, world, cx, cy, cz, radius, targets);
            if (targets.isEmpty()) return 0;
            packets.broadcastPacketBatch(targets, batchBuilder.get());
            return targets.size();
        } finally {
            packets.releaseConnectionScratch(targets);
        }
    }

    static int emitBatchAsync(
            NativePacketAccess packets, World world, double cx, double cy, double cz, double radius,
            Supplier<List<Packet<? super ClientGamePacketListener>>> batchBuilder
    ) {
        List<Connection> targets = snapshotNearby(packets, world, cx, cy, cz, radius);
        if (targets.isEmpty()) return 0;
        long routeKey = PackedPos.packChunkFromBlock((int) Math.floor(cx), (int) Math.floor(cz));
        packets.executeOnShard(routeKey, () -> packets.broadcastPacketBatch(targets, batchBuilder.get()));
        return targets.size();
    }

    static int emitWithLod(
            NativePacketAccess packets, World world, double cx, double cy, double cz,
            double effectiveRadius, int fullPoints, ParticleFx.LodPolicy lod,
            IntFunction<List<Packet<? super ClientGamePacketListener>>> batchForPoints
    ) {
        List<Connection> near = packets.borrowConnectionScratch();
        try {
            LodBuckets extra = collectLodBuckets(packets, world, cx, cy, cz, effectiveRadius, lod, near);
            int total = near.size() + sizeOf(extra.mid) + sizeOf(extra.far);
            if (total == 0) return 0;
            dispatchLodTiers(packets, near, extra, fullPoints, lod, batchForPoints);
            return total;
        } finally {
            packets.releaseConnectionScratch(near);
        }
    }

    private static LodBuckets collectLodBuckets(
            NativePacketAccess packets, World world, double cx, double cy, double cz,
            double effectiveRadius, ParticleFx.LodPolicy lod, List<Connection> near
    ) {
        double nearSq = lod.nearRadiusSq();
        double midSq = lod.midRadiusSq();
        LodBuckets extra = new LodBuckets();
        NearbyPlayerQuery.forEachWithinRadiusWithDistanceSq(world, cx, cy, cz, effectiveRadius, (player, distSq) -> {
            Connection conn = packets.resolveConnection(player);
            if (conn == null || !packets.isPlayReady(conn)) return;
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

        List<Packet<? super ClientGamePacketListener>> nearBatch = sendTier(packets, near, nearPoints, null, -1, batchForPoints);
        List<Packet<? super ClientGamePacketListener>> midBatch = sendTier(packets, extra.mid, midPoints, nearBatch, nearPoints, batchForPoints);
        sendTier(packets, extra.far, farPoints, midBatch != null ? midBatch : nearBatch, midBatch != null ? midPoints : nearPoints, batchForPoints);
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

    private static int sizeOf(@Nullable List<Connection> list) {
        return list != null ? list.size() : 0;
    }

    private static void fillNearby(
            NativePacketAccess packets, World world, double x, double y, double z, double radius, List<Connection> out
    ) {
        NearbyPlayerQuery.forEachWithinRadius(world, x, y, z, radius, player -> {
            Connection conn = packets.resolveConnection(player);
            if (conn != null && packets.isPlayReady(conn)) out.add(conn);
        });
    }

    private static List<Connection> snapshotNearby(
            NativePacketAccess packets, World world, double x, double y, double z, double radius
    ) {
        List<Connection> out = new ArrayList<>(8);
        fillNearby(packets, world, x, y, z, radius, out);
        return out;
    }
}
