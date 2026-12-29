package com.aether.engine.virtualblock;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.spatial.PackedPos;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lock-free chunk-indexed registry of virtual block anchors backed by primitive-long tables and
 * copy-on-write per-chunk arrays for outbound packet rewrites and inbound action checks.
 */
@ThreadSafe
final class VirtualBlockRegistry {

    record AnchorSlice(long[] positions, VirtualBlockProvider[] providers) {
        @HotPath
        @Nullable VirtualBlockProvider find(long packedPos) {
            for (int i = 0; i < positions.length; i++) {
                if (positions[i] == packedPos) {
                    return providers[i];
                }
            }
            return null;
        }
    }

    private static final class ChunkEntry {
        volatile AnchorSlice slice;

        ChunkEntry(long packedPos, VirtualBlockProvider provider) {
            this.slice = new AnchorSlice(new long[]{packedPos}, new VirtualBlockProvider[]{provider});
        }
    }

    private static final class WorldAnchors {
        final ConcurrentChainedLong2ObjectHashTable<ChunkEntry> chunks = new ConcurrentChainedLong2ObjectHashTable<>();
    }

    private final Map<UUID, WorldAnchors> worlds = new ConcurrentHashMap<>();
    private final Object mutationLock = new Object();
    private final AtomicInteger activeCount = new AtomicInteger();

    @HotPath
    boolean hasAnchors() {
        return activeCount.get() > 0;
    }

    int anchorCount() {
        return activeCount.get();
    }

    Registration register(UUID worldId, int x, int y, int z, VirtualBlockProvider provider) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(provider, "provider");
        long chunkKey = PackedPos.packChunkFromBlock(x, z);
        long packedPos = PackedPos.packBlock(x, y, z);
        synchronized (mutationLock) {
            WorldAnchors world = worlds.computeIfAbsent(worldId, ignored -> new WorldAnchors());
            ChunkEntry entry = world.chunks.get(chunkKey);
            if (entry == null) {
                world.chunks.put(chunkKey, new ChunkEntry(packedPos, provider));
                activeCount.incrementAndGet();
            } else {
                addOrReplace(entry, packedPos, provider);
            }
        }
        return () -> unregister(worldId, x, y, z, provider);
    }

    boolean unregister(UUID worldId, int x, int y, int z, @Nullable VirtualBlockProvider expected) {
        Objects.requireNonNull(worldId, "worldId");
        long chunkKey = PackedPos.packChunkFromBlock(x, z);
        long packedPos = PackedPos.packBlock(x, y, z);
        synchronized (mutationLock) {
            WorldAnchors world = worlds.get(worldId);
            if (world == null) return false;
            ChunkEntry entry = world.chunks.get(chunkKey);
            if (entry == null) return false;
            return removeFromChunk(worldId, world, chunkKey, entry, packedPos, expected);
        }
    }

    @HotPath
    boolean hasWorldAnchors(UUID worldId) {
        return activeCount.get() > 0 && worlds.containsKey(worldId);
    }

    @HotPath
    @Nullable VirtualBlockProvider find(UUID worldId, int x, int y, int z) {
        if (activeCount.get() == 0) return null;
        WorldAnchors world = worlds.get(worldId);
        if (world == null) return null;
        ChunkEntry entry = world.chunks.get(PackedPos.packChunkFromBlock(x, z));
        return entry == null ? null : entry.slice.find(PackedPos.packBlock(x, y, z));
    }

    @HotPath
    @Nullable AnchorSlice chunkSlice(UUID worldId, int chunkX, int chunkZ) {
        if (activeCount.get() == 0) return null;
        WorldAnchors world = worlds.get(worldId);
        if (world == null) return null;
        ChunkEntry entry = world.chunks.get(PackedPos.packChunk(chunkX, chunkZ));
        return entry == null ? null : entry.slice;
    }

    void clear() {
        synchronized (mutationLock) {
            worlds.clear();
            activeCount.set(0);
        }
    }

    private void addOrReplace(ChunkEntry entry, long packedPos, VirtualBlockProvider provider) {
        AnchorSlice prev = entry.slice;
        int n = prev.positions.length;
        for (int i = 0; i < n; i++) {
            if (prev.positions[i] == packedPos) {
                VirtualBlockProvider[] nextProviders = prev.providers.clone();
                nextProviders[i] = provider;
                entry.slice = new AnchorSlice(prev.positions, nextProviders);
                return;
            }
        }
        long[] nextPositions = Arrays.copyOf(prev.positions, n + 1);
        VirtualBlockProvider[] nextProviders = Arrays.copyOf(prev.providers, n + 1);
        nextPositions[n] = packedPos;
        nextProviders[n] = provider;
        entry.slice = new AnchorSlice(nextPositions, nextProviders);
        activeCount.incrementAndGet();
    }

    private boolean removeFromChunk(
            UUID worldId, WorldAnchors world, long chunkKey, ChunkEntry entry,
            long packedPos, @Nullable VirtualBlockProvider expected
    ) {
        AnchorSlice prev = entry.slice;
        int idx = indexOf(prev.positions, packedPos);
        if (idx < 0) return false;
        if (expected != null && prev.providers[idx] != expected) return false;
        int n = prev.positions.length;
        if (n == 1) {
            world.chunks.remove(chunkKey);
            if (world.chunks.isEmpty()) worlds.remove(worldId, world);
        } else {
            long[] nextPositions = new long[n - 1];
            VirtualBlockProvider[] nextProviders = new VirtualBlockProvider[n - 1];
            System.arraycopy(prev.positions, 0, nextPositions, 0, idx);
            System.arraycopy(prev.positions, idx + 1, nextPositions, idx, n - idx - 1);
            System.arraycopy(prev.providers, 0, nextProviders, 0, idx);
            System.arraycopy(prev.providers, idx + 1, nextProviders, idx, n - idx - 1);
            entry.slice = new AnchorSlice(nextPositions, nextProviders);
        }
        activeCount.decrementAndGet();
        return true;
    }

    private static int indexOf(long[] positions, long target) {
        for (int i = 0; i < positions.length; i++) {
            if (positions[i] == target) return i;
        }
        return -1;
    }
}
