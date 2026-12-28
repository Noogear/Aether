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
 * Per-world chunk bucket index with lock-free reads backed by Moonrise's primitive-long
 * {@link ConcurrentChainedLong2ObjectHashTable}. Writers serialize per key, so a late add
 * cannot revive a detached bucket. Readers may hold a live set while it drains.
 */
@HotPath
@ThreadSafe
public final class ChunkBucketGrid<T> {

    private final Map<UUID, WorldBuckets<T>> worlds = new ConcurrentHashMap<>();

    /** Per-world lookup handle avoiding repeated world-map lookups inside chunk rectangle loops. */
    public static final class WorldBuckets<T> {
        private final ConcurrentChainedLong2ObjectHashTable<Set<T>> table = new ConcurrentChainedLong2ObjectHashTable<>();

        public boolean isEmpty() {
            return table.isEmpty();
        }

        /** Read-only to callers. A concurrent removal can empty a previously returned set. */
        @HotPath
        public @Nullable Set<T> get(long chunkKey) {
            return table.get(chunkKey);
        }

        void add(long chunkKey, T element) {
            while (true) {
                Set<T> bucket = table.get(chunkKey);
                if (bucket == null) {
                    Set<T> created = ConcurrentHashMap.newKeySet(4);
                    created.add(element);
                    bucket = table.putIfAbsent(chunkKey, created);
                    if (bucket == null) return;
                }
                synchronized (bucket) {
                    // Published sets start populated. An empty one was detached while we waited.
                    if (bucket.isEmpty()) continue;
                    bucket.add(element);
                    return;
                }
            }
        }

        void remove(long chunkKey, T element) {
            Set<T> bucket = table.get(chunkKey);
            if (bucket == null) return;
            synchronized (bucket) {
                if (bucket.remove(element) && bucket.isEmpty()) table.remove(chunkKey, bucket);
            }
        }
    }

    public void add(UUID worldId, long chunkKey, T element) {
        writableWorld(worldId).add(chunkKey, element);
    }

    /** Removes {@code element} from {@code (worldId, chunkKey)} and retires the bucket when empty. */
    public void remove(UUID worldId, long chunkKey, T element) {
        WorldBuckets<T> world = worlds.get(worldId);
        if (world != null) world.remove(chunkKey, element);
    }

    /** Relocates {@code element} between chunks within {@code worldId}. */
    public void relocate(UUID worldId, long prevChunkKey, long nextChunkKey, T element) {
        WorldBuckets<T> world = writableWorld(worldId);
        if (prevChunkKey != nextChunkKey) world.remove(prevChunkKey, element);
        world.add(nextChunkKey, element);
    }

    private WorldBuckets<T> writableWorld(UUID worldId) {
        return worlds.computeIfAbsent(worldId, ignored -> new WorldBuckets<>());
    }

    /** Returns the per-world chunk lookup view, or {@code null} before the first insert or after world removal. */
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
}
