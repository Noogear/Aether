package com.aether.engine.scene;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.ChunkBucketGrid;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Package-private world-partitioned chunk bucket index, per-world view-radius histogram,
 * long-range outlier set, and early-stop Chebyshev-ring chunk walker for {@link SceneTracker}.
 */
@ThreadSafe
final class SceneSpatialIndex {

    private static final double LONG_RANGE_THRESHOLD_BLOCKS = 64.0D;

    @FunctionalInterface
    interface BucketVisitor {
        /** Visits a non-empty chunk bucket; returns {@code false} to terminate outer rings early. */
        boolean visit(long chunkKey, Set<ManagedScene> scenes);
    }

    private final ChunkBucketGrid<ManagedScene> grid = new ChunkBucketGrid<>();
    private final Map<UUID, Set<ManagedScene>> longRangeScenes = new ConcurrentHashMap<>();
    private final Map<UUID, SceneRadiusHistogram> worldRadii = new ConcurrentHashMap<>();

    void add(ManagedScene scene) {
        double radius = scene.viewers().viewRadiusBlocks();
        if (radius > LONG_RANGE_THRESHOLD_BLOCKS) {
            longRangeScenes.computeIfAbsent(scene.worldId(), ignored -> ConcurrentHashMap.newKeySet()).add(scene);
        } else {
            worldRadii.computeIfAbsent(scene.worldId(), ignored -> new SceneRadiusHistogram())
                    .increment(SceneRadiusHistogram.chunkRadiusOf(radius));
        }
        grid.add(scene.worldId(), scene.chunkKey(), scene);
    }

    void remove(ManagedScene scene) {
        grid.remove(scene.worldId(), scene.chunkKey(), scene);
        double radius = scene.viewers().viewRadiusBlocks();
        if (radius > LONG_RANGE_THRESHOLD_BLOCKS) {
            Set<ManagedScene> set = longRangeScenes.get(scene.worldId());
            if (set != null) {
                set.remove(scene);
                if (set.isEmpty()) longRangeScenes.remove(scene.worldId(), set);
            }
            return;
        }
        SceneRadiusHistogram hist = worldRadii.get(scene.worldId());
        if (hist != null) hist.decrement(SceneRadiusHistogram.chunkRadiusOf(radius));
    }

    void relocate(ManagedScene scene, long prevChunk, long nextChunk) {
        grid.relocate(scene.worldId(), prevChunk, nextChunk, scene);
    }

    void removeWorld(UUID worldId) {
        grid.removeWorld(worldId);
        longRangeScenes.remove(worldId);
        worldRadii.remove(worldId);
    }

    void clear() {
        grid.clear();
        longRangeScenes.clear();
        worldRadii.clear();
    }

    @Nullable Set<ManagedScene> bucketSet(UUID worldId, long chunkKey) {
        return grid.bucketSet(worldId, chunkKey);
    }

    @Nullable Set<ManagedScene> longRangeOf(UUID worldId) {
        return longRangeScenes.get(worldId);
    }

    /** Visits non-empty scene chunk buckets around {@code (centerCx, centerCz)} in nearest-first Chebyshev rings. */
    void forEachRingBucket(UUID worldId, int centerCx, int centerCz, BucketVisitor visitor) {
        ChunkBucketGrid.WorldBuckets<ManagedScene> world = grid.world(worldId);
        if (world == null || world.isEmpty()) return;
        int scanRadius = scanChunkRadiusFor(worldId);
        if (!visitChunk(world, centerCx, centerCz, visitor)) return;
        for (int r = 1; r <= scanRadius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                if (!visitChunk(world, centerCx + dx, centerCz - r, visitor)) return;
                if (!visitChunk(world, centerCx + dx, centerCz + r, visitor)) return;
            }
            for (int dz = -r + 1; dz <= r - 1; dz++) {
                if (!visitChunk(world, centerCx - r, centerCz + dz, visitor)) return;
                if (!visitChunk(world, centerCx + r, centerCz + dz, visitor)) return;
            }
        }
    }

    private static boolean visitChunk(
            ChunkBucketGrid.WorldBuckets<ManagedScene> world, int cx, int cz, BucketVisitor visitor
    ) {
        long chunkKey = PackedPos.packChunk(cx, cz);
        Set<ManagedScene> scenes = world.get(chunkKey);
        return scenes == null || visitor.visit(chunkKey, scenes);
    }

    private int scanChunkRadiusFor(UUID worldId) {
        SceneRadiusHistogram h = worldRadii.get(worldId);
        return h != null ? h.maxRadius() : SceneRadiusHistogram.DEFAULT_SCAN_CHUNK_RADIUS;
    }
}
