package com.aether.sky.app.world;

import com.aether.core.db.SqlSession;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.world.ChunkOccupancyScanner.EntityMode;
import com.aether.engine.world.ChunkOccupancyScanner.ScanRequest;
import com.aether.engine.world.ChunkOccupancyScanner.ScanResult;
import com.aether.engine.world.ChunkOccupancyScanner;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.repository.IslandStore;
import com.aether.sky.app.storage.SkySchema;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** Physical-truth island cell cleaner and lease-backed recycled slot drainer. */
public final class IslandSlotCleaner {
    private static final int SCAN_WAVE = 16;
    private static final long LEASE_MS = 120_000L;

    private record Lease(long slot, long until) {}

    private final SkyService sky;
    private final SkySchema t;
    private final WorldEditEngine edits;
    private final ChunkOccupancyScanner scanner;
    private CompletableFuture<Void> draining = CompletableFuture.completedFuture(null);

    public IslandSlotCleaner(AetherPlugin plugin, SkyService sky, SkySchema schema) {
        this.sky = sky;
        t = schema;
        edits = plugin.get(WorldEditEngine.class);
        scanner = plugin.get(ChunkOccupancyScanner.class);
    }

    public CompletableFuture<Void> clearIsland(Island island) {
        return clearArea(island.area().resize(island.area().maxSizeChunks()));
    }

    private CompletableFuture<Void> clearArea(Island.Area area) {
        List<World> worlds = List.copyOf(sky.worlds());
        if (worlds.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException("No managed sky worlds bound"));
        }
        int minCx = area.minX() >> 4, maxCx = area.maxX() >> 4;
        int minCz = area.minZ() >> 4, maxCz = area.maxZ() >> 4;
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (World world : worlds) {
            var dim = Objects.requireNonNull(sky.dimension(world), () -> "Unbound world " + world.getName());
            var req = new ScanRequest(minCx, minCz, maxCx, maxCz, dim.biome(), EntityMode.NON_PLAYER, SCAN_WAVE);
            var clearOpt = new WorldEditEngine.ClearOptions(true, dim.biome());
            chain = chain.thenCompose(v -> scanner.scan(world, req))
                    .thenCompose(res -> clearScanned(world, res, clearOpt));
        }
        return chain;
    }

    private CompletableFuture<Void> clearScanned(
            World world, ScanResult res, WorldEditEngine.ClearOptions clearOpt
    ) {
        long[] chunks = res.chunkKeys();
        long[] orphans = res.orphanEntityChunkKeys();
        CompletableFuture<Void> step = chunks.length == 0
                ? CompletableFuture.completedFuture(null)
                : edits.clearChunkSet(world, chunks, clearOpt).thenApply(done -> null);
        if (orphans.length == 0) return step;
        return step.thenCompose(v -> edits.purgeOrphanEntityChunks(world, orphans).thenApply(done -> null));
    }

    public synchronized CompletableFuture<Void> drain(IslandStore store, int maxSlots) {
        if (!sky.ready()) return CompletableFuture.completedFuture(null);
        if (draining.isDone()) draining = drainBatch(store, maxSlots);
        return draining.copy();
    }

    private CompletableFuture<Void> drainBatch(IslandStore store, int maxSlots) {
        String mode = store.profile.id();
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
            for (Lease lease : claimed) chain = chain.thenCompose(v -> drainOne(store, lease));
            return chain;
        });
    }

    private CompletableFuture<Void> drainOne(IslandStore store, Lease lease) {
        String mode = store.profile.id();
        if (!sky.ready() || sky.profile() != store.profile) {
            return CompletableFuture.failedFuture(new IllegalStateException("Sky not ready for recycled slot drain"));
        }
        var grid = store.grid;
        long cell = grid.slot(lease.slot);
        var area = new Island.Area(PackedPos.chunkX(cell), PackedPos.chunkZ(cell),
                grid.spacing(), grid.maximum(), grid.maximum(), 0);
        return clearArea(area).thenCompose(v -> {
            if (!sky.ready() || sky.profile() != store.profile) {
                return CompletableFuture.failedFuture(new IllegalStateException("Sky stopped before drain commit"));
            }
            return t.db.writeVoidAsync(s ->
                    s.update("UPDATE " + t.recycled + " SET cleaned=1,drain_lease_until=0"
                                    + " WHERE game_mode=? AND spiral_index=? AND drain_lease_until=?",
                            p -> p.setString(1, mode).setLong(2, lease.slot).setLong(3, lease.until)));
        });
    }

    private @Nullable Lease claim(SqlSession s, String mode) {
        long now = System.currentTimeMillis();
        Long slot = s.queryOne("SELECT spiral_index FROM " + t.recycled
                        + " WHERE game_mode=? AND cleaned=0 AND drain_lease_until<=?"
                        + " ORDER BY spiral_index LIMIT 1" + t.rowLock(),
                p -> p.setString(1, mode).setLong(2, now),
                r -> r.getLong(1));
        if (slot == null) return null;
        long until = now + LEASE_MS;
        s.update("UPDATE " + t.recycled + " SET drain_lease_until=? WHERE game_mode=? AND spiral_index=?",
                p -> p.setLong(1, until).setString(2, mode).setLong(3, slot));
        return new Lease(slot, until);
    }
}
