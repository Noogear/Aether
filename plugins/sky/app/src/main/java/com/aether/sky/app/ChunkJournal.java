package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.Island;
import com.aether.sky.app.storage.IslandBinary;
import com.aether.sky.app.storage.SkySchema;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class ChunkJournal {
    record Dirty(Map<String, LongOpenHashSet> blocks, Map<String, LongOpenHashSet> biomes) {
        Dirty() { this(new HashMap<>(), new HashMap<>()); }

        synchronized boolean add(String world, long key, boolean biome) {
            var data = biome ? biomes : blocks;
            return data.computeIfAbsent(world, ignored -> new LongOpenHashSet()).add(key);
        }

        boolean merge(Dirty other) {
            if (other == this) return false;
            Map<String, LongOpenHashSet> copyBlocks = new HashMap<>();
            Map<String, LongOpenHashSet> copyBiomes = new HashMap<>();
            synchronized (other) {
                other.blocks.forEach((w, s) -> copyBlocks.put(w, s.clone()));
                other.biomes.forEach((w, s) -> copyBiomes.put(w, s.clone()));
            }
            boolean changed = false;
            synchronized (this) {
                for (var e : copyBlocks.entrySet()) {
                    changed |= blocks.computeIfAbsent(e.getKey(), ignored -> new LongOpenHashSet()).addAll(e.getValue());
                }
                for (var e : copyBiomes.entrySet()) {
                    changed |= biomes.computeIfAbsent(e.getKey(), ignored -> new LongOpenHashSet()).addAll(e.getValue());
                }
            }
            return changed;
        }

        synchronized Map<String, LongOpenHashSet> union() {
            Map<String, LongOpenHashSet> merged = new HashMap<>();
            blocks.forEach((w, s) -> merged.put(w, s.clone()));
            biomes.forEach((w, s) -> merged.computeIfAbsent(w, ignored -> new LongOpenHashSet()).addAll(s));
            return merged;
        }
    }

    private static final class FastDirty {
        private volatile LongOpenHashSet[] blockSets;
        private volatile LongOpenHashSet[] biomeSets;

        FastDirty(int worldCount) {
            int cap = Math.max(1, worldCount);
            this.blockSets = new LongOpenHashSet[cap];
            this.biomeSets = new LongOpenHashSet[cap];
        }

        boolean contains(int worldIdx, long key, boolean biome) {
            LongOpenHashSet[] arr = biome ? biomeSets : blockSets;
            if (worldIdx < 0 || worldIdx >= arr.length) return false;
            LongOpenHashSet set = arr[worldIdx];
            return set != null && set.contains(key);
        }

        synchronized boolean add(int worldIdx, long key, boolean biome) {
            if (worldIdx < 0) return false;
            LongOpenHashSet[] arr = biome ? biomeSets : blockSets;
            LongOpenHashSet cur = worldIdx < arr.length ? arr[worldIdx] : null;
            if (cur != null && cur.contains(key)) return false;
            LongOpenHashSet next = cur == null ? new LongOpenHashSet(8) : cur.clone();
            next.add(key);
            LongOpenHashSet[] updated = worldIdx < arr.length ? arr.clone() : java.util.Arrays.copyOf(arr, worldIdx + 1);
            updated[worldIdx] = next;
            if (biome) biomeSets = updated;
            else blockSets = updated;
            return true;
        }
    }

    private record Entry(UUID island, String world, long key, boolean biome) {}
    private record Lease(long slot, long until, Dirty dirty) {}

    private final SkyRuntime sky;
    private final SkySchema t;
    private final WorldEditEngine edits;
    private final WriteBehindBatcher<Entry> batcher;
    private final Cache<UUID, FastDirty> knownDirty;
    private CompletableFuture<Void> draining = CompletableFuture.completedFuture(null);

    ChunkJournal(SkyRuntime sky) {
        this.sky = sky;
        t = sky.tables;
        edits = sky.plugin.get(WorldEditEngine.class);
        long max = Math.max(4096L, sky.config.storage().hotCacheSize() * 2L);
        knownDirty = Caffeine.newBuilder().maximumSize(max).build();
        batcher = new WriteBehindBatcher<>(
                sky.plugin.io(BackgroundIoExecutor.IoDomain.DATABASE),
                128, 32,
                this::flushBatch,
                sky::log
        );
    }

    void mark(UUID id, World world, int x, int z) {
        int worldIdx = sky.skyWorlds.worldIndex(world);
        if (worldIdx < 0) return;
        long key = PackedPos.packChunkFromBlock(x, z);
        FastDirty seen = knownDirty.getIfPresent(id);
        if (seen != null && seen.contains(worldIdx, key, false)) return;
        if (seen == null) seen = knownDirty.get(id, ignored -> new FastDirty(sky.skyWorlds.worldCount()));
        if (!seen.add(worldIdx, key, false)) return;
        batcher.enqueue(new Entry(id, world.getName(), key, false));
    }

    CompletableFuture<Void> record(UUID island, World world, long[] keys, boolean biomes) {
        int worldIdx = sky.skyWorlds.worldIndex(world);
        String worldName = world.getName();
        FastDirty seen = knownDirty.get(island, ignored -> new FastDirty(sky.skyWorlds.worldCount()));
        Dirty delta = new Dirty();
        for (long key : keys) {
            if (worldIdx < 0 || seen.add(worldIdx, key, biomes)) delta.add(worldName, key, biomes);
        }
        if (delta.blocks.isEmpty() && delta.biomes.isEmpty()) return CompletableFuture.completedFuture(null);
        return t.db.writeVoidAsync(s -> appendSync(s, island, delta));
    }

    void evict(UUID island) {
        knownDirty.invalidate(island);
    }

    CompletableFuture<Void> flushAll() {
        return batcher.flushAsync().thenApply(ignored -> null);
    }

    void periodicFlush() {
        batcher.flushIfPending();
    }

    void shutdown() {
        batcher.close();
    }

    private void flushBatch(List<Entry> batch) {
        Map<UUID, Dirty> grouped = new LinkedHashMap<>();
        for (Entry e : batch) {
            if (knownDirty.getIfPresent(e.island) == null) continue;
            grouped.computeIfAbsent(e.island, ignored -> new Dirty()).add(e.world, e.key, e.biome);
        }
        if (grouped.isEmpty()) return;
        t.db.writeTransactionVoid(s -> {
            for (var item : grouped.entrySet()) {
                appendSync(s, item.getKey(), item.getValue());
            }
        });
    }

    private void appendSync(SqlSession s, UUID island, Dirty changes) {
        Dirty previous = read(s, island, true);
        if (previous == null) {
            knownDirty.invalidate(island);
            return;
        }
        seedFastDirty(island, previous);
        if (!previous.merge(changes)) return;
        s.update("UPDATE " + t.islands + " SET dirty_chunks_blob=?,dirty_biomes=? WHERE id=?",
                p -> p.setBytes(1, IslandBinary.chunks(previous.blocks))
                        .setBytes(2, IslandBinary.chunks(previous.biomes))
                        .setString(3, island.toString()));
    }

    private void seedFastDirty(UUID island, Dirty dirty) {
        FastDirty seen = knownDirty.get(island, ignored -> new FastDirty(sky.skyWorlds.worldCount()));
        for (var e : dirty.blocks.entrySet()) {
            int idx = indexByName(e.getKey());
            if (idx >= 0) e.getValue().forEach((long k) -> seen.add(idx, k, false));
        }
        for (var e : dirty.biomes.entrySet()) {
            int idx = indexByName(e.getKey());
            if (idx >= 0) e.getValue().forEach((long k) -> seen.add(idx, k, true));
        }
    }

    private int indexByName(String name) {
        try {
            return sky.skyWorlds.worldIndex(sky.skyWorlds.byName(name));
        } catch (IllegalArgumentException missing) {
            return -1;
        }
    }

    private @Nullable Dirty read(SqlSession s, UUID id, boolean lock) {
        String suffix = lock ? t.rowLock() : "";
        return s.queryOne("SELECT dirty_chunks_blob,dirty_biomes FROM " + t.islands + " WHERE id=?" + suffix,
                p -> p.setString(1, id.toString()),
                r -> new Dirty(IslandBinary.chunks(r.getBytes(1)), IslandBinary.chunks(r.getBytes(2))));
    }

    CompletableFuture<Dirty> snapshot(UUID id) {
        return flushAll().thenCompose(v -> t.db.readAsync(s -> {
            Dirty dirty = read(s, id, false);
            if (dirty == null) throw new IllegalStateException("Missing island " + id);
            seedFastDirty(id, dirty);
            return dirty;
        }));
    }

    CompletableFuture<Void> clear(Island island) {
        return snapshot(island.id())
                .thenCompose(dirty -> erase(dirty, island.area().resize(island.area().maxSizeChunks())))
                .thenCompose(v -> t.db.writeVoidAsync(s -> {
                    s.update("UPDATE " + t.islands + " SET dirty_chunks_blob=NULL,dirty_biomes=NULL WHERE id=?",
                            p -> p.setString(1, island.id().toString()));
                    knownDirty.invalidate(island.id());
                }));
    }

    private CompletableFuture<Void> erase(Dirty dirty, Island.Area area) {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (var entry : dirty.union().entrySet()) {
            World world = sky.world(entry.getKey());
            long[] keys = entry.getValue().toLongArray();
            for (long key : keys) {
                if (!area.contains(PackedPos.chunkX(key) << 4, PackedPos.chunkZ(key) << 4)) {
                    throw new IllegalStateException("Dirty chunk outside reserved cell");
                }
            }
            var options = new WorldEditEngine.ClearOptions(true, sky.dimension(world).biome());
            chain = chain.thenCompose(v -> edits.clearChunkSet(world, keys, options).thenApply(done -> null));
        }
        return chain;
    }

    synchronized CompletableFuture<Void> drain() {
        if (!sky.ready()) return CompletableFuture.completedFuture(null);
        if (draining.isDone()) draining = drainBatch(sky.mode().id(), sky.config.storage().drainBatch());
        return draining.copy();
    }

    private CompletableFuture<Void> drainBatch(String mode, int maxSlots) {
        List<Lease> leases = new ArrayList<>();
        return t.db.writeAsync(s -> {
            for (int i = 0; i < maxSlots; i++) {
                Lease next = claim(s, mode);
                if (next == null) break;
                leases.add(next);
            }
            return leases;
        }).thenCompose(claimed -> {
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (Lease lease : claimed) chain = chain.thenCompose(v -> drainOne(mode, lease));
            return chain;
        });
    }

    private CompletableFuture<Void> drainOne(String mode, Lease lease) {
        var grid = sky.repo.store.grid;
        long cell = grid.slot(lease.slot);
        var area = new Island.Area(PackedPos.chunkX(cell), PackedPos.chunkZ(cell), grid.spacing(), grid.maximum(), grid.maximum(), 0);
        return erase(lease.dirty, area).thenCompose(v -> t.db.writeVoidAsync(s ->
                s.update("UPDATE " + t.recycled + " SET dirty_chunks_blob=NULL,dirty_biomes=NULL,drain_lease_until=0"
                                + " WHERE game_mode=? AND spiral_index=? AND drain_lease_until=?",
                        p -> p.setString(1, mode).setLong(2, lease.slot).setLong(3, lease.until))));
    }

    private @Nullable Lease claim(SqlSession s, String mode) {
        long now = System.currentTimeMillis();
        Lease next = s.queryOne("SELECT spiral_index,dirty_chunks_blob,dirty_biomes FROM " + t.recycled
                        + " WHERE game_mode=? AND drain_lease_until<=? AND (dirty_chunks_blob IS NOT NULL OR dirty_biomes IS NOT NULL)"
                        + " ORDER BY spiral_index LIMIT 1" + t.rowLock(),
                p -> p.setString(1, mode).setLong(2, now),
                r -> new Lease(r.getLong(1), now + 120_000,
                        new Dirty(IslandBinary.chunks(r.getBytes(2)), IslandBinary.chunks(r.getBytes(3)))));
        if (next != null) {
            s.update("UPDATE " + t.recycled + " SET drain_lease_until=? WHERE game_mode=? AND spiral_index=?",
                    p -> p.setLong(1, next.until).setString(2, mode).setLong(3, next.slot));
        }
        return next;
    }
}
