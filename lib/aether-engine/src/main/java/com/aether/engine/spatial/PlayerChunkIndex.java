package com.aether.engine.spatial;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.ChunkBucketGrid;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Package-private lock-free chunk index of tracked players backed by {@link ChunkBucketGrid}.
 * Enables off-main-thread O(nearby chunks) player discovery without scanning all online players
 * or touching Moonrise's single-threaded {@code NearbyPlayers}.
 */
@HotPath
@ThreadSafe
final class PlayerChunkIndex {

    private final ChunkBucketGrid<PlayerSpatialRecord> grid = new ChunkBucketGrid<>();
    private final AtomicLong topologyVersion = new AtomicLong(0L);

    long topologyVersion() {
        return topologyVersion.get();
    }

    /**
     * Synchronizes a tracked player's chunk membership. Returns immediately without locking or writes
     * when the player stays within the same 16x16 chunk and world.
     */
    @HotPath
    boolean syncPosition(PlayerSpatialRecord rec, UUID worldId, double x, double z) {
        if (rec.disconnected || Double.isNaN(x) || Double.isNaN(z)) return false;
        long nextChunk = PackedPos.packChunkFromBlock((int) Math.floor(x), (int) Math.floor(z));
        if (nextChunk == rec.indexedChunkKey && worldId.equals(rec.indexedWorldId)) {
            return false;
        }
        return relocateLocked(rec, worldId, nextChunk);
    }

    /** Detaches a player from their currently indexed chunk bucket (on world reset, disconnect, or close). */
    void removePlayer(PlayerSpatialRecord rec) {
        synchronized (rec) {
            UUID prevWorld = rec.indexedWorldId;
            if (prevWorld == null) return;
            long prevChunk = rec.indexedChunkKey;
            rec.indexedWorldId = null;
            grid.remove(prevWorld, prevChunk, rec);
            topologyVersion.incrementAndGet();
        }
    }

    /** Iterates every tracked player within horizontal Euclidean {@code radiusBlocks} of {@code (x, z)}. */
    @HotPath
    void forEachInRadius(UUID worldId, double x, double z, double radiusBlocks, Consumer<UUID> visitor) {
        scan(worldId, x, z, radiusBlocks, visitor, (v, rec) -> v.accept(rec.playerId));
    }

    /** Iterates matching {@link PlayerSpatialRecord} entries directly without secondary map lookups. */
    @HotPath
    void forEachRecordInRadius(UUID worldId, double x, double z, double radiusBlocks, Consumer<PlayerSpatialRecord> visitor) {
        scan(worldId, x, z, radiusBlocks, visitor, Consumer::accept);
    }

    private <T> void scan(UUID worldId, double x, double z, double radiusBlocks,
                          T visitor, java.util.function.BiConsumer<T, PlayerSpatialRecord> deliver) {
        if (!Double.isFinite(radiusBlocks) || radiusBlocks < 0.0D) {
            throw new IllegalArgumentException("radiusBlocks must be finite and >= 0: " + radiusBlocks);
        }
        ChunkBucketGrid.WorldBuckets<PlayerSpatialRecord> world = grid.world(worldId);
        if (world == null || world.isEmpty()) return;
        int minCx = ((int) Math.floor(x - radiusBlocks)) >> 4;
        int maxCx = ((int) Math.floor(x + radiusBlocks)) >> 4;
        int minCz = ((int) Math.floor(z - radiusBlocks)) >> 4;
        int maxCz = ((int) Math.floor(z + radiusBlocks)) >> 4;
        double radiusSq = radiusBlocks * radiusBlocks;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                Set<PlayerSpatialRecord> bucket = world.get(PackedPos.packChunk(cx, cz));
                if (bucket != null) {
                    visitBucket(bucket, worldId, x, z, radiusSq, visitor, deliver);
                }
            }
        }
    }

    void clear() {
        grid.clear();
        topologyVersion.incrementAndGet();
    }

    private boolean relocateLocked(PlayerSpatialRecord rec, UUID nextWorldId, long nextChunk) {
        synchronized (rec) {
            if (rec.disconnected) return false;
            UUID prevWorld = rec.indexedWorldId;
            if (prevWorld != null) {
                if (nextChunk == rec.indexedChunkKey && nextWorldId.equals(prevWorld)) return false;
                grid.remove(prevWorld, rec.indexedChunkKey, rec);
            }
            grid.add(nextWorldId, nextChunk, rec);
            rec.indexedWorldId = nextWorldId;
            rec.indexedChunkKey = nextChunk;
            topologyVersion.incrementAndGet();
            return true;
        }
    }

    private static <T> void visitBucket(
            Set<PlayerSpatialRecord> bucket, UUID worldId, double x, double z, double radiusSq,
            T visitor, java.util.function.BiConsumer<T, PlayerSpatialRecord> deliver
    ) {
        for (PlayerSpatialRecord rec : bucket) {
            if (rec.disconnected || !worldId.equals(rec.worldId)) continue;
            double distSq = rec.distanceSquared2D(x, z, rec.player);
            if (distSq <= radiusSq) deliver.accept(visitor, rec);
        }
    }
}
