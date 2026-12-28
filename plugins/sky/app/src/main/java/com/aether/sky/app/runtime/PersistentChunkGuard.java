package com.aether.sky.app.runtime;

import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import org.bukkit.World;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Inspects ticket metadata without generating terrain or enumerating all plugin chunks. */
final class PersistentChunkGuard {
    private static final int BATCH = 2048;
    private final SkyRuntime sky;

    PersistentChunkGuard(SkyRuntime sky) { this.sky = sky; }

    CompletableFuture<IslandData> reserve(UUID actor, String name, String blueprint) {
        return reserve(actor, name, blueprint, 1, 0);
    }

    private CompletableFuture<IslandData> reserve(UUID actor, String name, String blueprint, long from, int attempts) {
        if (!sky.ready() || attempts >= 1024) return CompletableFuture.failedFuture(new SkyProblem("errors.protected-chunks"));
        var repo = sky.repository();
        return sky.db().readAsync(s -> repo.store.candidate(s, from)).thenCompose(slot ->
                available(slot.area(), 0).thenCompose(ok -> {
                    if (!ok) return reserve(actor, name, blueprint, slot.index() + 1, attempts + 1);
                    return sky.db().writeAsync(s -> {
                        if (!sky.ready() || sky.repository() != repo) throw new SkyProblem("errors.stale");
                        UUID id = repo.store.reserve(s, slot, actor, name, blueprint, sky.flags, sky.worldDirectory.keys());
                        return id == null ? null : repo.required(s, id);
                    }).thenCompose(data -> data == null ? reserve(actor, name, blueprint, 1, attempts + 1)
                            : CompletableFuture.completedFuture(data));
                }));
    }

    CompletableFuture<Void> requireFree(Island.Area area) {
        return requireFree(area, 0);
    }

    CompletableFuture<Void> requireFree(Island.Area area, int previousSize) {
        return available(area, previousSize).thenAccept(ok -> {
            if (!ok) throw new SkyProblem("errors.protected-chunks");
        });
    }

    private CompletableFuture<Boolean> available(Island.Area area, int previousSize) {
        var scan = new Scan(area.sizeChunks(), previousSize);
        var policy = sky.config().worlds();
        long slot = sky.repository().store.grid.indexOf(area.gridX(), area.gridZ());
        if (policy.reserved().test(slot) || policy.spawn().overlaps(area)) return CompletableFuture.completedFuture(false);
        List<World> worlds = List.copyOf(sky.worlds());
        if (worlds.isEmpty()) return CompletableFuture.completedFuture(false);
        var scheduler = sky.plugin.scheduler();
        var result = scheduler.supplyGlobal(() -> {
            for (World world : worlds) {
                var spawn = world.getSpawnLocation();
                if (area.contains(spawn.getBlockX(), spawn.getBlockZ())) return false;
            }
            return free(worlds, area, scan, 0);
        });
        int total = Math.multiplyExact(scan.count(), worlds.size());
        for (int offset = BATCH; offset < total; offset += BATCH) {
            int next = offset;
            result = result.thenCompose(ok -> !ok ? CompletableFuture.completedFuture(false)
                    : CompletableFuture.supplyAsync(() -> free(worlds, area, scan, next), task -> scheduler.runGlobalDelayed(1, task)));
        }
        return result;
    }

    /** Map a dense cursor to the new cells only. Even and odd diameters round toward different edges. */
    record Scan(int size, int previous) {
        Scan {
            if (previous < 0 || previous >= size) throw new IllegalArgumentException("Invalid expansion");
        }

        int count() { return size * size - previous * previous; }

        int cell(int ordinal) {
            if (previous == 0) return ordinal;
            int margin = size / 2 - previous / 2;
            int offset = ordinal - margin * size;
            if (offset < 0) return ordinal;
            int width = size - previous;
            if (offset >= previous * width) return ordinal + previous * previous;
            int column = offset % width;
            return (margin + offset / width) * size + (column < margin ? column : column + previous);
        }
    }

    private boolean free(List<World> worlds, Island.Area area, Scan scan, int start) {
        int size = area.sizeChunks(), perWorld = scan.count();
        int end = Math.min(start + BATCH, perWorld * worlds.size());
        for (int i = start; i < end; i++) {
            World world = worlds.get(i / perWorld);
            int cell = scan.cell(i % perWorld);
            int x = area.minChunkX() + cell % size;
            int z = area.minChunkZ() + cell / size;
            if (world.isChunkForceLoaded(x, z)) return false;
            // Tickets can exist before a chunk finishes loading. The coordinate lookup only reads ticket metadata.
            for (var plugin : world.getPluginChunkTickets(x, z)) if (plugin != sky.plugin) return false;
        }
        return true;
    }
}
