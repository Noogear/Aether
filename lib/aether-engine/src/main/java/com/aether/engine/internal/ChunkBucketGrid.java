package com.aether.engine.internal;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Engine-internal lock-free per-world chunk bucket index backed by Moonrise's primitive-long
 * {@link ConcurrentChainedLong2ObjectHashTable}. Handles bucket retirement races atomically so
 * concurrent readers never observe orphaned chunk sets, and exposes zero Moonrise types in its API.
 */
@HotPath
@ThreadSafe
public final class ChunkBucketGrid<T> {

    private final Map<UUID, WorldBuckets<T>> worlds = new ConcurrentHashMap<>();

    /** Per-world lookup handle avoiding repeated world-map lookups inside chunk rectangle loops. */
    public static final class WorldBuckets<T> {
        private final ConcurrentChainedLong2ObjectHashTable<Bucket<T>> table = new ConcurrentChainedLong2ObjectHashTable<>();

        public boolean isEmpty() {
            return table.isEmpty();
        }

        /** Returns the live concurrent set for {@code chunkKey}, or {@code null} when absent or empty. */
        @HotPath
        public @Nullable Set<T> get(long chunkKey) {
            Bucket<T> bucket = table.get(chunkKey);
            return (bucket == null || bucket.elements.isEmpty()) ? null : bucket.elements;
        }

        void add(long chunkKey, T element) {
            while (true) {
                Bucket<T> bucket = table.get(chunkKey);
                if (bucket == null) {
                    bucket = new Bucket<>();
                    Bucket<T> raced = table.putIfAbsent(chunkKey, bucket);
                    if (raced != null) bucket = raced;
                }
                if (bucket.tryAdd(element)) return;
                table.remove(chunkKey, bucket);
            }
        }

        void remove(long chunkKey, T element) {
            Bucket<T> bucket = table.get(chunkKey);
            if (bucket != null && bucket.removeAndRetireIfEmpty(element)) {
                table.remove(chunkKey, bucket);
            }
        }
    }

    /** Inserts {@code element} into {@code (worldId, chunkKey)}, retrying if a bucket retires concurrently. */
    public void add(UUID worldId, long chunkKey, T element) {
        worlds.computeIfAbsent(worldId, ignored -> new WorldBuckets<>()).add(chunkKey, element);
    }

    /** Removes {@code element} from {@code (worldId, chunkKey)} and retires the bucket when empty. */
    public void remove(UUID worldId, long chunkKey, T element) {
        WorldBuckets<T> world = worlds.get(worldId);
        if (world != null) world.remove(chunkKey, element);
    }

    /** Relocates {@code element} between chunks within {@code worldId}. */
    public void relocate(UUID worldId, long prevChunkKey, long nextChunkKey, T element) {
        WorldBuckets<T> world = worlds.get(worldId);
        if (world != null) world.remove(prevChunkKey, element);
        add(worldId, nextChunkKey, element);
    }

    /** Returns the per-world chunk lookup view, or {@code null} when no buckets exist for {@code worldId}. */
    @HotPath
    public @Nullable WorldBuckets<T> world(UUID worldId) {
        return worlds.get(worldId);
    }

    /** Convenience lookup returning the live element set for {@code (worldId, chunkKey)}, or {@code null}. */
    @HotPath
    public @Nullable Set<T> bucketSet(UUID worldId, long chunkKey) {
        WorldBuckets<T> world = worlds.get(worldId);
        return world != null ? world.get(chunkKey) : null;
    }

    public void removeWorld(UUID worldId) {
        worlds.remove(worldId);
    }

    public void clear() {
        worlds.clear();
    }

    private static final class Bucket<T> {
        final Set<T> elements = ConcurrentHashMap.newKeySet();
        private boolean retired;

        synchronized boolean tryAdd(T element) {
            if (retired) return false;
            elements.add(element);
            return true;
        }

        synchronized boolean removeAndRetireIfEmpty(T element) {
            elements.remove(element);
            if (elements.isEmpty()) {
                retired = true;
                return true;
            }
            return false;
        }
    }
}
