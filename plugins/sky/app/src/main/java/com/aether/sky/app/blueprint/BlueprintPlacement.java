package com.aether.sky.app.blueprint;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.world.BlockEditBatch;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.WorldEditEngine;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.world.WorldDirectory;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.structure.StructureRotation;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** Places a blueprint in each managed dimension. */
public final class BlueprintPlacement {
    private final AetherPlugin plugin;
    private final WorldDirectory worlds;
    private final BlueprintCatalog catalog;

    public BlueprintPlacement(AetherPlugin plugin, WorldDirectory worlds, BlueprintCatalog catalog) {
        this.plugin = plugin;
        this.worlds = worlds;
        this.catalog = catalog;
    }

    public CompletableFuture<Void> paste(IslandData data, World world) {
        var edits = plugin.get(WorldEditEngine.class);
        var plan = catalog.require(data.blueprint());
        var dim = Objects.requireNonNull(worlds.dimension(world), () -> "Unbound world " + world.getName());
        return catalog.template(data.blueprint(), dim.environment())
                .thenApplyAsync(t -> prepare(data.area(), world, t), plugin.io(BackgroundIoExecutor.IoDomain.DISK))
                .thenCompose(batch -> edits.applyBatch(world, batch, WorldEditEngine.PasteOptions.ISLAND_PASTE)
                        .thenCompose(result -> {
                            if (result.chunksTouched() != batch.chunkCount()) throw new SkyProblem("errors.paste");
                            var biome = plan.biomes().get(dim.environment());
                            if (biome == null || biome.equals(dim.biome())) return CompletableFuture.completedFuture(null);
                            return edits.fillBiomes(world, batch.chunkKeys(), biome, WorldEditEngine.BiomeFillOptions.DEFAULT);
                        }))
                .thenRun(() -> {
                    String dims = data.meta().getOrDefault("dimensions", "");
                    data.meta().put("dimensions", dims + "|" + dim.environment().name() + "|");
                    if (dim.environment() == World.Environment.NORMAL) {
                        data.homes().put("main", IslandSpot.at(anchor(data.view(), world)));
                    }
                });
    }

    private static BlockEditBatch prepare(Island.Area area, World world, ChunkTemplate t) {
        int ax = t.originX(), ay = t.originY(), az = t.originZ();
        int x = Math.subtractExact(area.anchorX(), ax);
        int z = Math.subtractExact(area.anchorZ(), az);
        int y = Math.subtractExact(area.baseY(), ay);
        if (!area.contains(x, z) || !area.contains(x + t.sizeX() - 1, z + t.sizeZ() - 1)
                || y < world.getMinHeight() || (long) y + t.sizeY() > world.getMaxHeight()) {
            throw new SkyProblem("errors.bounds");
        }
        var batch = t.toEditBatch(x + t.originX(), y + t.originY(), z + t.originZ(), StructureRotation.NONE, true);
        if (batch.isEmpty()) throw new SkyProblem("errors.empty");
        return batch;
    }

    public static Location anchor(Island island, World world) {
        var area = island.area();
        return new Location(world, area.anchorX() + 0.5, area.baseY() + 3, area.anchorZ() + 0.5);
    }
}
