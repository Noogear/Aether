package com.aether.sky.app.blueprint;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.ChunkRegionScanner;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.TemplateContent.Actor;
import com.aether.engine.world.TemplateContent;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.blueprint.BlueprintGeometry.Point;
import com.aether.sky.app.snapshot.SnapshotEntity;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.World;
import org.bukkit.block.Biome;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Owns one capture. Only the live column read runs on the chunk thread. */
final class BlueprintCapture {
    private record Column(ChunkTemplate blocks, Biome[] biomes, List<SnapshotEntity> actors) {}
    private final AetherPlugin plugin;
    private final BackgroundIoExecutor disk;
    private final World world;
    private final RegionBox box;
    private final boolean saveAir;
    private final ChunkTemplate.Builder builder;
    private final int width, depth, worldMinY;
    private final Map<Biome, String> palette = new IdentityHashMap<>();
    private final List<Actor> actors = new ArrayList<>();
    private final String[] biomes;

    private BlueprintCapture(AetherPlugin plugin, World world, RegionBox box, Point origin, boolean saveAir) {
        this.plugin = plugin;
        this.disk = plugin.io(BackgroundIoExecutor.IoDomain.DISK);
        this.world = world;
        this.box = box;
        this.saveAir = saveAir;
        width = box.maxX() - box.minX() + 1;
        depth = box.maxZ() - box.minZ() + 1;
        int height = box.maxY() - box.minY() + 1;
        worldMinY = world.getMinHeight();
        BlueprintGeometry.checkSize(width, height, depth);
        BlueprintGeometry.checkWindow(box, worldMinY, world.getMaxHeight() - 1);
        builder = ChunkTemplate.builder(width, height, depth, origin.x() - box.minX(), origin.y() - box.minY(),
                origin.z() - box.minZ());
        biomes = new String[width * height * depth];
    }

    static CompletableFuture<ChunkTemplate> capture(AetherPlugin plugin, World world, RegionBox box,
                                                    Point origin, boolean saveAir) {
        return plugin.io(BackgroundIoExecutor.IoDomain.DISK)
                .supply(() -> new BlueprintCapture(plugin, world, box, origin, saveAir)).thenCompose(BlueprintCapture::scan);
    }

    private CompletableFuture<ChunkTemplate> scan() {
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
            for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
                int x = cx, z = cz;
                chain = chain.thenCompose(v -> read(x, z));
            }
        }
        return chain.thenApplyAsync(v -> builder.build().withContent(new TemplateContent(saveAir, biomes, actors)), disk);
    }

    private CompletableFuture<Void> read(int cx, int cz) {
        int x = Math.max(cx << 4, box.minX()), z = Math.max(cz << 4, box.minZ());
        var slice = new RegionBox(x, box.minY(), z, Math.min((cx << 4) + 15, box.maxX()),
                box.maxY(), Math.min((cz << 4) + 15, box.maxZ()));
        return world.getChunkAtAsync(cx, cz)
                .thenCompose(chunk -> plugin.scheduler().supplyAtChunk(world, cx, cz, () -> {
                    if (!world.isChunkLoaded(cx, cz)) throw new SkyProblem("errors.chunk", cx, cz);
                    return new Column(ChunkRegionScanner.captureRegion(world, slice, x, box.minY(), z),
                            ChunkRegionScanner.captureBiomes(world, cx, cz), SnapshotEntity.capture(chunk));
                }))
                .thenAcceptAsync(column -> merge(column, x, z), disk);
    }

    private void merge(Column column, int x0, int z0) {
        var t = column.blocks();
        for (int i = 0; i < t.volume(); i++) {
            int x = i % t.sizeX(), y = i / (t.sizeX() * t.sizeZ()), z = i / t.sizeX() % t.sizeZ();
            int dx = x + x0 - box.minX(), dz = z + z0 - box.minZ();
            int cell = BlueprintLayers.cell(x0 + x, box.minY() + y, z0 + z, worldMinY);
            biomes[(y * depth + dz) * width + dx] = palette.computeIfAbsent(column.biomes()[cell], BlueprintCapture::key);
            String state = t.stateAt(x, y, z);
            if ("minecraft:air".equals(state)) continue;
            builder.set(dx, y, dz, state);
            byte[] nbt = t.blockEntityNbtAt(x, y, z);
            if (nbt != null) builder.setBlockEntityNbt(dx, y, dz, nbt);
        }
        for (var entity : column.actors()) include(entity);
    }

    private static String key(Biome biome) {
        return RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME).getKeyOrThrow(biome).toString();
    }

    private void include(SnapshotEntity entity) {
        var at = entity.spot();
        if (at.x() < box.minX() || at.x() >= box.maxX() + 1 || at.y() < box.minY() || at.y() >= box.maxY() + 1
                || at.z() < box.minZ() || at.z() >= box.maxZ() + 1) return;
        actors.add(Actor.fromSnapshot(at.x() - box.minX(), at.y() - box.minY(), at.z() - box.minZ(),
                at.yaw(), at.pitch(), entity.data().getAsString()));
    }
}
