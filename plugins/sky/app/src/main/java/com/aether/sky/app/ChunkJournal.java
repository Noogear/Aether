package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.Island;
import com.aether.sky.app.storage.SkySchema;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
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

    static final class FastDirty {
        private final Int2ObjectOpenHashMap<LongOpenHashSet> queued = new Int2ObjectOpenHashMap<>(2);
        private volatile LongOpenHashSet[] blockSets;
        private volatile LongOpenHashSet[] biomeSets;

        FastDirty(int worldCount) {
            int cap = Math.max(1, worldCount);
            this.blockSets = new LongOpenHashSet[cap];
            this.biomeSets = new LongOpenHashSet[cap];
        }

        boolean contains(int worldIdx, long key, boolean biome) {
            LongOpenHashSet[] arr = biome ? biomeSets : blockSets;
            if (worldIdx >= arr.length) return false;
            LongOpenHashSet set = arr[worldIdx];
            return set != null && set.contains(key);
        }

        synchronized void enqueue(int worldIdx, long key, Runnable submit) {
            if (contains(worldIdx, key, false)) return;
            var pending = queued.computeIfAbsent(worldIdx, (int ignored) -> new LongOpenHashSet());
            if (pending.contains(key)) return;
            submit.run();
            pending.add(key);
        }

        synchronized void confirm(int worldIdx, LongOpenHashSet keys, boolean biome) {
            if (!biome) {
                var pending = queued.get(worldIdx);
                if (pending != null) {
                    pending.removeAll(keys);
                    if (pending.isEmpty()) queued.remove(worldIdx);
                }
            }
            LongOpenHashSet[] arr = biome ? biomeSets : blockSets;
            var cur = worldIdx < arr.length ? arr[worldIdx] : null;
            if (cur != null && cur.containsAll(keys)) return;
            var next = cur == null ? keys.clone() : cur.clone();
            if (cur != null) next.addAll(keys);
            var updated = java.util.Arrays.copyOf(arr, Math.max(arr.length, worldIdx + 1));
            updated[worldIdx] = next;
            if (biome) biomeSets = updated;
            else blockSets = updated;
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

    ChunkJournal(SkyRuntime sky, SkySchema schema) {
        this.sky = sky;
        t = schema;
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
        if (worldIdx < 0) throw new IllegalArgumentException("Unmanaged world: " + world.getName());
        long key = PackedPos.packChunkFromBlock(x, z);
        FastDirty seen = knownDirty.getIfPresent(id);
        if (seen != null && seen.contains(worldIdx, key, false)) return;
        if (seen == null) seen = knownDirty.get(id, ignored -> new FastDirty(sky.skyWorlds.worldCount()));
        seen.enqueue(worldIdx, key, () -> batcher.enqueue(new Entry(id, world.getName(), key, false)));
    }

    CompletableFuture<Void> record(UUID island, World world, long[] keys, boolean biomes) {
        int worldIdx = sky.skyWorlds.worldIndex(world);
        if (worldIdx < 0) throw new IllegalArgumentException("Unmanaged world: " + world.getName());
        String worldName = world.getName();
        FastDirty seen = knownDirty.get(island, ignored -> new FastDirty(sky.skyWorlds.worldCount()));
        Dirty delta = new Dirty();
        for (long key : keys) {
            if (!seen.contains(worldIdx, key, biomes)) delta.add(worldName, key, biomes);
        }
        if (delta.blocks.isEmpty() && delta.biomes.isEmpty()) return CompletableFuture.completedFuture(null);
        return t.db.writeVoidAsync(s -> {
            if (!appendSync(s, island, delta)) throw new IllegalStateException("Missing island " + island);
        }).thenRun(() -> seedFastDirty(island, delta));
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
            grouped.computeIfAbsent(e.island, ignored -> new Dirty()).add(e.world, e.key, e.biome);
        }
        if (grouped.isEmpty()) return;
        t.db.writeTransactionVoid(s -> grouped.entrySet().removeIf(item ->
                !appendSync(s, item.getKey(), item.getValue())));
        grouped.forEach(this::seedFastDirty);
    }

    private boolean appendSync(SqlSession s, UUID island, Dirty changes) {
        Dirty previous = read(s, island, true);
        if (previous == null) {
            knownDirty.invalidate(island);
            return false;
        }
        if (!previous.merge(changes)) return true;
        s.update("UPDATE " + t.islands + " SET dirty_chunks_blob=?,dirty_biomes=? WHERE id=?",
                p -> p.setBytes(1, IslandBinary.chunks(previous.blocks))
                        .setBytes(2, IslandBinary.chunks(previous.biomes))
                        .setString(3, island.toString()));
        return true;
    }

    private void seedFastDirty(UUID island, Dirty dirty) {
        FastDirty seen = knownDirty.get(island, ignored -> new FastDirty(sky.skyWorlds.worldCount()));
        for (var e : dirty.blocks.entrySet()) {
            int idx = indexByName(e.getKey());
            if (idx >= 0) seen.confirm(idx, e.getValue(), false);
        }
        for (var e : dirty.biomes.entrySet()) {
            int idx = indexByName(e.getKey());
            if (idx >= 0) seen.confirm(idx, e.getValue(), true);
        }
    }

    private int indexByName(String name) {
        return sky.skyWorlds.worldIndex(name);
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
