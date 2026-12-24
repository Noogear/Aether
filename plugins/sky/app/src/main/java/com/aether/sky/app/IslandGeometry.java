package com.aether.sky.app;

import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandGeometryService;
import com.aether.sky.api.SkyChangeEvent;
import com.aether.sky.api.SkyProblem;
import org.bukkit.entity.Player;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

record IslandGeometry(SkyRuntime sky) implements IslandGeometryService {
    @Override
    public CompletableFuture<Island> setSizeChunks(UUID id, int sizeChunks) {
        return sky.repo.edit(id, null, SkyChangeEvent.Kind.RESIZE, data -> {
            if (sizeChunks < data.area.sizeChunks()) throw new SkyProblem("errors.shrink");
            data.area = data.area.resize(sizeChunks);
        }).thenApply(IslandData::view);
    }

    @Override
    public CompletableFuture<Island> setSizeChunks(Island expected, int size, UUID actor,
                                                    com.aether.core.db.SqlSession.SqlVoidWork onCommit) {
        UUID id = expected.id();
        return sky.repo.locked(id, () -> sky.repo.load(id).thenCompose(old -> {
            if (old.version != expected.version() || !sky.flags.allowed(old, actor, "upgrade")) throw new SkyProblem("errors.stale");
            if (size < old.area.sizeChunks()) throw new SkyProblem("errors.shrink");
            var next = old.copy();
            next.area = old.area.resize(size);
            var kind = size == old.area.sizeChunks() ? null : SkyChangeEvent.Kind.RESIZE;
            return sky.repo.save(old, next, actor, kind, onCommit).thenApply(IslandData::view);
        }));
    }

    @Override
    public void preview(Player viewer, Island island, int sizeChunks) {
        var area = island.area().resize(sizeChunks);
        if (!island.equals(sky.at(viewer.getLocation()))) throw new SkyProblem("errors.preview");
        int y = viewer.getLocation().getBlockY();
        var box = new RegionBox(area.minX(), y - 5, area.minZ(), area.maxX(), y + 12, area.maxZ());
        var scene = sky.plugin.get(SceneOverlayKit.class).selection(viewer.getUniqueId(), viewer.getWorld(), box);
        var close = sky.plugin.container().scope().register(scene);
        sky.plugin.scheduler().runGlobalDelayed(100, close::close);
    }
}
