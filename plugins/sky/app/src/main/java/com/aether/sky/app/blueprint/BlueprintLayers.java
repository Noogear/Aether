package com.aether.sky.app.blueprint;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.world.WorldEditEngine.ColumnBiome;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.snapshot.SnapshotEntity;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Converts local payloads to world-aligned biome columns and per-region entity batches off tick. */
final class BlueprintLayers {
    private BlueprintLayers() {}

    static List<ColumnBiome> biomes(BlueprintGeometry geometry, World world) {
        if (!geometry.source().content().hasBiomes()) return List.of();
        var w = geometry.window();
        List<ColumnBiome> result = new ArrayList<>();
        Map<String, Biome> palette = new HashMap<>();
        int minY = world.getMinHeight(), length = (world.getMaxHeight() - minY) * 4;
        for (int cx = w.minX() >> 4; cx <= w.maxX() >> 4; cx++) {
            for (int cz = w.minZ() >> 4; cz <= w.maxZ() >> 4; cz++) {
                @Nullable Biome[] cells = new Biome[length];
                populate(geometry, palette, cells, minY, cx, cz);
                result.add(new ColumnBiome(PackedPos.packChunk(cx, cz), cells));
            }
        }
        return result;
    }

    private static void populate(BlueprintGeometry g, Map<String, Biome> palette, @Nullable Biome[] cells,
                                 int minY, int cx, int cz) {
        var w = g.window();
        int maxZ = Math.min((cz << 2) + 3, w.maxZ() >> 2);
        int maxX = Math.min((cx << 2) + 3, w.maxX() >> 2);
        var content = g.source().content();
        for (int qy = w.minY() >> 2; qy <= w.maxY() >> 2; qy++) {
            int y = sample(qy, w.minY(), w.maxY());
            for (int qz = Math.max(cz << 2, w.minZ() >> 2); qz <= maxZ; qz++) {
                int z = sample(qz, w.minZ(), w.maxZ());
                for (int qx = Math.max(cx << 2, w.minX() >> 2); qx <= maxX; qx++) {
                    int x = sample(qx, w.minX(), w.maxX());
                    String name = content.biome(g.index(x, y, z));
                    var biome = palette.computeIfAbsent(name, BlueprintLayers::resolve);
                    cells[cell(x, y, z, minY)] = biome;
                }
            }
        }
    }

    static int sample(int quart, int low, int high) {
        return Math.clamp((quart << 2) + 2, low, high);
    }

    static int cell(int x, int y, int z, int minY) {
        return ((y - minY) >> 2) << 4 | (z & 12) | (x >> 2 & 3);
    }

    private static Biome resolve(String name) {
        var key = NamespacedKey.fromString(name);
        var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
        var biome = key == null ? null : registry.get(key);
        if (biome == null) throw new SkyProblem("schem-biome", name);
        return biome;
    }

    // Adding a large world coordinate can round a rotated point up to the excluded outer face.
    static double translate(int base, double relative, int size) {
        return Math.min(base + relative, Math.nextDown((double) base + size));
    }

    static Long2ObjectMap<List<SnapshotEntity>> entities(BlueprintGeometry g, World world) {
        var actors = g.source().content().entities();
        if (actors.isEmpty()) return Long2ObjectMaps.emptyMap();
        Long2ObjectMap<List<SnapshotEntity>> result = new Long2ObjectOpenHashMap<>();
        String key = world.key().toString();
        for (var actor : actors) {
            double x = translate(g.x(), actor.x(), g.source().sizeX());
            double y = translate(g.y(), actor.y(), g.source().sizeY());
            double z = translate(g.z(), actor.z(), g.source().sizeZ());
            if (!g.contains(x, y, z)) continue;
            var data = actor.at(x, y, z, SnapshotEntity::eligibleType);
            var spot = new IslandSpot(key, x, y, z, actor.yaw(), actor.pitch());
            long chunk = PackedPos.packChunk((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4);
            result.computeIfAbsent(chunk, ignored -> new ArrayList<>()).add(new SnapshotEntity(spot, data));
        }
        return result;
    }
}
