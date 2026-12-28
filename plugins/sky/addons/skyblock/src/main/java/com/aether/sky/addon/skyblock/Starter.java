package com.aether.sky.addon.skyblock;

import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.ChunkTemplateImporters.SlotItem;
import com.aether.engine.world.ChunkTemplateImporters;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

final class Starter {
    static final List<SlotItem> DEFAULT_CHEST = List.of(
            new SlotItem(0, "minecraft:ice", 1),
            new SlotItem(1, "minecraft:lava_bucket", 1),
            new SlotItem(2, "minecraft:wheat_seeds", 1),
            new SlotItem(3, "minecraft:oak_sapling", 1),
            new SlotItem(4, "minecraft:ice", 1),
            new SlotItem(5, "minecraft:melon_slice", 1)
    );

    private final List<SlotItem> chestItems;

    Starter(List<SlotItem> chestItems) {
        this.chestItems = List.copyOf(chestItems);
    }

    // A cleared generation cannot be repopulated by a late disk read.
    static final class Slot {
        private volatile @Nullable ChunkTemplate value;

        CompletableFuture<ChunkTemplate> read(KeyedCoalescer.Loads<Slot, ChunkTemplate> loads, Supplier<ChunkTemplate> load) {
            var hit = value;
            if (hit != null) return CompletableFuture.completedFuture(hit);
            return loads.async(this, () -> {
                var cached = value;
                if (cached != null) return cached;
                var fresh = load.get();
                value = fresh;
                return fresh;
            });
        }
    }

    private final Map<World.Environment, Slot> cache = new ConcurrentHashMap<>();

    int clearCache() {
        int retained = cache.size();
        cache.clear();
        return retained;
    }

    Slot slot(World.Environment env) { return cache.computeIfAbsent(env, ignored -> new Slot()); }

    CompletableFuture<ChunkTemplate> load(Path folder, World.Environment env, KeyedCoalescer.Loads<Slot, ChunkTemplate> loads) {
        return slot(env).read(loads, () -> {
            var file = folder.resolve("classic_" + env.name().toLowerCase(java.util.Locale.ROOT) + ".aeth");
            return loadOrCreate(file, env, chestItems);
        });
    }

    private static ChunkTemplate loadOrCreate(Path path, World.Environment env, List<SlotItem> chestItems) {
        try {
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(path.getParent());
                ChunkTemplate built = build(env, chestItems);
                built.saveToFile(path);
                return built;
            }
            ChunkTemplate loaded = ChunkTemplate.loadFromFile(path);
            return env == World.Environment.NORMAL
                    ? loaded.withBlockEntityNbtForPrefix("minecraft:chest", ChunkTemplateImporters.chest(chestItems))
                    : loaded;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    static ChunkTemplate build(World.Environment env, List<SlotItem> chestItems) {
        var template = ChunkTemplate.builder(7, 10, 7, 3, 0, 3);
        String ground = switch (env) {
            case NORMAL -> "minecraft:grass_block";
            case NETHER -> "minecraft:netherrack";
            case THE_END -> "minecraft:end_stone";
            default -> throw new IllegalArgumentException("Unsupported dimension");
        };
        for (int x = 0; x < 7; x++) {
            for (int z = 0; z < 7; z++) {
                int r = Math.abs(x - 3) + Math.abs(z - 3);
                if (r <= 4) template.set(x, 2, z, ground);
                if (r <= 3) template.set(x, 1, z, env == World.Environment.NORMAL ? "minecraft:dirt" : ground);
                if (r <= 1) template.set(x, 0, z, "minecraft:stone");
            }
        }
        template.set(3, 0, 3, "minecraft:bedrock");
        if (env != World.Environment.NORMAL) {
            returnGate(template, env);
            return template.build();
        }
        tree(template);
        template.set(5, 3, 3, "minecraft:chest[facing=west]");
        template.setBlockEntityNbt(5, 3, 3, ChunkTemplateImporters.chest(chestItems));
        return template.build();
    }

    private static void returnGate(ChunkTemplate.Builder t, World.Environment env) {
        if (env == World.Environment.THE_END) {
            t.set(5, 2, 5, "minecraft:end_portal");
            return;
        }
        for (int x = 1; x <= 4; x++) {
            for (int y = 2; y <= 6; y++) {
                boolean frame = x == 1 || x == 4 || y == 2 || y == 6;
                t.set(x, y, 5, frame ? "minecraft:obsidian" : "minecraft:nether_portal[axis=x]");
            }
        }
    }

    private static void tree(ChunkTemplate.Builder template) {
        for (int y = 6; y <= 9; y++) {
            placeLeafLayer(template, y, y == 9 ? 1 : 3);
        }
        for (int y = 3; y <= 7; y++) {
            template.set(2, y, 2, "minecraft:oak_log");
        }
    }

    private static void placeLeafLayer(ChunkTemplate.Builder template, int y, int radius) {
        for (int x = 0; x < 5; x++) {
            for (int z = 0; z < 5; z++) {
                if (Math.abs(x - 2) + Math.abs(z - 2) <= radius) {
                    template.set(x, y, z, "minecraft:oak_leaves[persistent=false,distance=1]");
                }
            }
        }
    }
}
