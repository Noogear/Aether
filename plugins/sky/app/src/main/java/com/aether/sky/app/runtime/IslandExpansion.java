package com.aether.sky.app.runtime;

import com.aether.core.db.SqlSession;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class IslandExpansion {
    private final SkyRuntime sky;

    IslandExpansion(SkyRuntime sky) { this.sky = sky; }

    CompletableFuture<Island> resize(UUID islandId, int newSizeChunks, @Nullable UUID actor) {
        return sky.repo.withIslandLock(islandId, () -> sky.repo.load(islandId).thenCompose(old -> {
            if (newSizeChunks == old.area().sizeChunks()) return CompletableFuture.completedFuture(old.view());
            return expandSystem(old, actor, newSizeChunks, s -> {}, () -> {});
        }));
    }

    CompletableFuture<Island> expandSystem(IslandData old, @Nullable UUID actor, int size,
                                            SqlSession.SqlVoidWork tier, Runnable committed) {
        IslandData next = expanded(old, size);
        return sky.chunks.requireFree(next.area(), old.area().sizeChunks()).thenCompose(v -> sky.repo.save(old, next, actor,
                SkyEvents.Changed.Kind.RESIZE, tier, committed)).thenApply(IslandData::view);
    }

    private IslandData expanded(IslandData old, int size) {
        int checked = sky.repo.store.grid.checkedSize(size);
        if (checked > old.area().maxSizeChunks()) throw new SkyProblem("errors.bounds");
        if (checked <= old.area().sizeChunks()) throw new SkyProblem("errors.shrink");
        IslandData next = old.copy();
        next.resize(old.area().resize(checked));
        return next;
    }

    CompletableFuture<Island> expand(IslandData old, UUID actor, int size, long price,
                                      SqlSession.SqlVoidWork tier, Runnable committed) {
        IslandData next = expanded(old, size);
        return sky.chunks.requireFree(next.area(), old.area().sizeChunks()).thenCompose(v -> sky.payments.purchase(actor, old.view(), price, null, "upgrade/size", delivered ->
                sky.repo.save(old, next, actor, SkyEvents.Changed.Kind.RESIZE, session -> {
                    tier.execute(session);
                    delivered.execute(session);
                }, committed))).thenApply(IslandData::view);
    }

    void previewExpansion(Player viewer, Island island, int nextSizeChunks) {
        var position = viewer.getLocation();
        if (!sky.worldDirectory.managed(position.getWorld())
                || !island.area().contains(position.getBlockX(), position.getBlockZ())) {
            throw new SkyProblem("errors.preview");
        }
        int checked = sky.repo.store.grid.checkedSize(nextSizeChunks);
        Island.Area expanded = island.area().resize(checked);
        int y = position.getBlockY();
        RegionBox box = new RegionBox(expanded.minX(), y - 2, expanded.minZ(), expanded.maxX(), y + 6, expanded.maxZ());
        sky.blueprintEditor.selection(viewer, box, 200);
    }
}
