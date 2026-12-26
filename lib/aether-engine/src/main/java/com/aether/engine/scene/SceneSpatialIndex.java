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
final class SceneSpatialIndex<T> {

    private static final double LONG_RANGE_THRESHOLD_BLOCKS = (SceneRadiusHistogram.MAX_SCAN_CHUNK_RADIUS - 1) * 16.0D;

    @FunctionalInterface
    interface BucketVisitor<T> {
        /** Visits a non-empty chunk bucket; returns {@code false} to terminate outer rings early. */
        boolean visit(long chunkKey, Set<T> scenes);
    }

    private final ChunkBucketGrid<T> grid = new ChunkBucketGrid<>();
    private final Map<UUID, Set<T>> longRangeScenes = new ConcurrentHashMap<>();
    private final Map<UUID, SceneRadiusHistogram> worldRadii = new ConcurrentHashMap<>();

    void add(UUID worldId, long chunkKey, double radius, T scene) {
        if (radius > LONG_RANGE_THRESHOLD_BLOCKS) {
            longRangeScenes.compute(worldId, (ignored, current) -> {
                Set<T> scenes = current == null ? ConcurrentHashMap.newKeySet() : current;
                scenes.add(scene);
                return scenes;
            });
        } else {
            worldRadii.computeIfAbsent(worldId, ignored -> new SceneRadiusHistogram())
                    .increment(SceneRadiusHistogram.chunkRadiusOf(radius));
        }
        grid.add(worldId, chunkKey, scene);
    }

    void remove(UUID worldId, long chunkKey, double radius, T scene) {
        grid.remove(worldId, chunkKey, scene);
        if (radius > LONG_RANGE_THRESHOLD_BLOCKS) {
            longRangeScenes.computeIfPresent(worldId, (ignored, scenes) -> {
                scenes.remove(scene);
                return scenes.isEmpty() ? null : scenes;
            });
            return;
        }
        SceneRadiusHistogram hist = worldRadii.get(worldId);
        if (hist != null) hist.decrement(SceneRadiusHistogram.chunkRadiusOf(radius));
    }

    void relocate(UUID worldId, T scene, long prevChunk, long nextChunk) {
        grid.relocate(worldId, prevChunk, nextChunk, scene);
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

    @Nullable Set<T> bucketSet(UUID worldId, long chunkKey) {
        return grid.bucketSet(worldId, chunkKey);
    }

    @Nullable Set<T> longRangeOf(UUID worldId) {
        return longRangeScenes.get(worldId);
    }

    /** Visits non-empty scene chunk buckets around {@code (centerCx, centerCz)} in nearest-first Chebyshev rings. */
    void forEachRingBucket(UUID worldId, int centerCx, int centerCz, BucketVisitor<T> visitor) {
        ChunkBucketGrid.WorldBuckets<T> world = grid.world(worldId);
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

    private static <T> boolean visitChunk(
            ChunkBucketGrid.WorldBuckets<T> world, int cx, int cz, BucketVisitor<T> visitor
    ) {
        long chunkKey = PackedPos.packChunk(cx, cz);
        Set<T> scenes = world.get(chunkKey);
        return scenes == null || visitor.visit(chunkKey, scenes);
    }

    private int scanChunkRadiusFor(UUID worldId) {
        SceneRadiusHistogram h = worldRadii.get(worldId);
        return h != null ? h.maxRadius() : SceneRadiusHistogram.DEFAULT_SCAN_CHUNK_RADIUS;
    }
}
