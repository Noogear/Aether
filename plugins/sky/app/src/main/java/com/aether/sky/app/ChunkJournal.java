package com.aether.sky.app;

import com.aether.sky.app.storage.IslandBinary;
import com.aether.sky.app.storage.SkySchema;
import com.aether.core.db.SqlSession;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.Island;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

final class ChunkJournal {
    record Dirty(Map<String, LongOpenHashSet> blocks, Map<String, LongOpenHashSet> biomes) {
        Dirty() { this(new HashMap<>(), new HashMap<>()); }

        synchronized void add(String world, long key, boolean biome) {
            var data = biome ? biomes : blocks;
            data.computeIfAbsent(world, ignored -> new LongOpenHashSet()).add(key);
        }

        synchronized void merge(Dirty other) {
            other.blocks.forEach((world, keys) -> blocks.computeIfAbsent(world, ignored -> new LongOpenHashSet()).addAll(keys));
            other.biomes.forEach((world, keys) -> biomes.computeIfAbsent(world, ignored -> new LongOpenHashSet()).addAll(keys));
        }

        Map<String, LongOpenHashSet> union() {
            Dirty all = new Dirty();
            all.merge(this);
            biomes.forEach((world, keys) -> all.blocks.computeIfAbsent(world, ignored -> new LongOpenHashSet()).addAll(keys));
            return all.blocks;
        }
    }

    private record Lease(long slot, long until, Dirty dirty) {}

    private final SkyRuntime sky;
    private final SkySchema t;
    private final WorldEditEngine edits;
    private final KeyedCoalescer<UUID> flushes;
    private CompletableFuture<Void> draining = CompletableFuture.completedFuture(null);
    private final Map<UUID, Dirty> pending = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<Void>> writing = new ConcurrentHashMap<>();

    ChunkJournal(SkyRuntime sky) {
        this.sky = sky;
        t = sky.tables;
        edits = sky.plugin.get(WorldEditEngine.class);
        flushes = sky.plugin.scheduler().asyncCoalescer(250, KeyedCoalescer.Mode.COALESCE_LEADING);
    }

    void mark(UUID id, World world, int x, int z) {
        pending.compute(id, (key, dirty) -> {
            if (dirty == null) dirty = new Dirty();
            dirty.add(world.getName(), PackedPos.packChunkFromBlock(x, z), false);
            return dirty;
        });
        flushes.submit(id, () -> flush(id).exceptionally(sky::log));
    }

    CompletableFuture<Void> record(UUID island, World world, long[] keys, boolean biomes) {
        var changes = new Dirty();
        for (long key : keys) changes.add(world.getName(), key, biomes);
        return append(island, changes);
    }

    synchronized CompletableFuture<Void> flush(UUID island) {
        Dirty batch = pending.remove(island);
        var last = writing.getOrDefault(island, CompletableFuture.completedFuture(null));
        if (batch == null) return last;
        var result = last.handle((v, ex) -> null).thenCompose(v -> append(island, batch));
        writing.put(island, result);
        result.whenComplete((v, failure) -> {
            if (failure != null) pending.compute(island, (id, newer) -> {
                if (newer != null) batch.merge(newer);
                return batch;
            });
            writing.remove(island, result);
        });
        return result;
    }

    synchronized CompletableFuture<Void> flushAll() {
        var work = new java.util.ArrayList<>(writing.values());
        for (UUID id : List.copyOf(pending.keySet())) work.add(flush(id));
        return CompletableFuture.allOf(work.toArray(CompletableFuture[]::new));
    }

    void shutdown() {
        flushes.close();
        flushAll().join();
    }

    private CompletableFuture<Void> append(UUID island, Dirty changes) {
        return t.db.writeVoidAsync(s -> {
            Dirty previous = read(s, island);
            previous.merge(changes);
            int rows = s.update("UPDATE " + t.islands + " SET dirty_chunks_blob=?,dirty_biomes=? WHERE id=?",
                    p -> p.setBytes(1, IslandBinary.chunks(previous.blocks)).setBytes(2, IslandBinary.chunks(previous.biomes))
                            .setString(3, island.toString()));
            if (rows != 1) throw new IllegalStateException("Dirty island missing");
        });
    }

    private Dirty read(SqlSession s, UUID id) {
        var result = s.queryOne("SELECT dirty_chunks_blob,dirty_biomes FROM " + t.islands + " WHERE id=?" + t.rowLock(),
                p -> p.setString(1, id.toString()), r -> new Dirty(IslandBinary.chunks(r.getBytes(1)), IslandBinary.chunks(r.getBytes(2))));
        if (result == null) throw new IllegalStateException("Missing island " + id);
        return result;
    }

    CompletableFuture<Dirty> snapshot(UUID id) {
        return flush(id).thenCompose(v -> t.db.readAsync(s -> read(s, id)));
    }

    CompletableFuture<Void> clear(Island island) {
        return snapshot(island.id()).thenCompose(dirty -> erase(dirty, island.area().resize(island.area().maxSizeChunks())))
                .thenCompose(v -> t.db.writeVoidAsync(s -> s.update("UPDATE " + t.islands +
                        " SET dirty_chunks_blob=NULL,dirty_biomes=NULL WHERE id=?", p -> p.setString(1, island.id().toString()))));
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
        if (draining.isDone()) draining = drain(sky.mode().id());
        return draining.copy();
    }

    private CompletableFuture<Void> drain(String mode) {
        return t.db.writeAsync(s -> claim(s, mode)).thenCompose(lease -> {
            if (lease == null) return CompletableFuture.completedFuture(null);
            var grid = sky.repo.store.grid;
            long cell = grid.slot(lease.slot);
            var area = new Island.Area(PackedPos.chunkX(cell), PackedPos.chunkZ(cell), grid.spacing(), grid.maximum(), grid.maximum(), 0);
            return erase(lease.dirty, area).thenCompose(v -> t.db.writeVoidAsync(s ->
                    s.update("UPDATE " + t.recycled + " SET dirty_chunks_blob=NULL,dirty_biomes=NULL,drain_lease_until=0" +
                                    " WHERE game_mode=? AND spiral_index=? AND drain_lease_until=?",
                            p -> p.setString(1, mode).setLong(2, lease.slot).setLong(3, lease.until))));
        });
    }

    private @Nullable Lease claim(SqlSession s, String mode) {
        long now = System.currentTimeMillis();
        Lease next = s.queryOne("SELECT spiral_index,dirty_chunks_blob,dirty_biomes FROM " + t.recycled +
                        " WHERE game_mode=? AND drain_lease_until<=? AND (dirty_chunks_blob IS NOT NULL OR dirty_biomes IS NOT NULL)" +
                        " ORDER BY spiral_index LIMIT 1" + t.rowLock(), p -> p.setString(1, mode).setLong(2, now),
                r -> new Lease(r.getLong(1), now + 120_000, new Dirty(IslandBinary.chunks(r.getBytes(2)), IslandBinary.chunks(r.getBytes(3)))));
        if (next != null) s.update("UPDATE " + t.recycled + " SET drain_lease_until=? WHERE game_mode=? AND spiral_index=?",
                p -> p.setLong(1, next.until).setString(2, mode).setLong(3, next.slot));
        return next;
    }
}
