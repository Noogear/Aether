package com.aether.sky.app.runtime;

import java.util.List;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import org.bukkit.World;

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
                available(slot.area()).thenCompose(ok -> {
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
        return available(area).thenAccept(ok -> {
            if (!ok) throw new SkyProblem("errors.protected-chunks");
        });
    }

    private CompletableFuture<Boolean> available(Island.Area area) {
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
            return free(worlds, area, 0);
        });
        int total = area.sizeChunks() * area.sizeChunks() * worlds.size();
        for (int offset = BATCH; offset < total; offset += BATCH) {
            int next = offset;
            result = result.thenCompose(ok -> !ok ? CompletableFuture.completedFuture(false)
                    : CompletableFuture.supplyAsync(() -> free(worlds, area, next), task -> scheduler.runGlobalDelayed(1, task)));
        }
        return result;
    }

    private boolean free(List<World> worlds, Island.Area area, int start) {
        int size = area.sizeChunks(), perWorld = size * size;
        int end = Math.min(start + BATCH, perWorld * worlds.size());
        for (int i = start; i < end; i++) {
            World world = worlds.get(i / perWorld);
            int x = area.minChunkX() + i % size;
            int z = area.minChunkZ() + i % perWorld / size;
            if (world.isChunkForceLoaded(x, z)) return false;
            // Tickets can exist before a chunk finishes loading. The coordinate lookup only reads ticket metadata.
            for (var plugin : world.getPluginChunkTickets(x, z)) if (plugin != sky.plugin) return false;
        }
        return true;
    }
}
