package com.aether.sky.addon.oneblock;

import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.world.ChunkTemplate;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Builds and caches the 1x1 bedrock Overworld anchor template and secondary return platforms. */
public final class OneBlockStarter {

    /** Internal OneBlock class {@code Slot}. */
    public static final class Slot {
        private volatile @Nullable ChunkTemplate value;

        public CompletableFuture<ChunkTemplate> read(
                KeyedCoalescer.Loads<Slot, ChunkTemplate> loads, Supplier<ChunkTemplate> load
        ) {
            ChunkTemplate hit = value;
            if (hit != null) return CompletableFuture.completedFuture(hit);
            return loads.async(this, () -> {
                ChunkTemplate cached = value;
                if (cached != null) return cached;
                ChunkTemplate fresh = load.get();
                value = fresh;
                return fresh;
            });
        }
    }

    private final Map<World.Environment, Slot> cache = new ConcurrentHashMap<>();

    public int clearCache() {
        int retained = cache.size();
        cache.clear();
        return retained;
    }

    public CompletableFuture<ChunkTemplate> load(
            Path folder, World.Environment env, KeyedCoalescer.Loads<Slot, ChunkTemplate> loads
    ) {
        Slot slot = cache.computeIfAbsent(env, ignored -> new Slot());
        return slot.read(loads, () -> {
            Path file = folder.resolve("oneblock_" + env.name().toLowerCase(Locale.ROOT) + ".aeth");
            return loadOrCreate(file, env);
        });
    }

    private static ChunkTemplate loadOrCreate(Path path, World.Environment env) {
        try {
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(path.getParent());
                ChunkTemplate built = build(env);
                built.saveToFile(path);
                return built;
            }
            return ChunkTemplate.loadFromFile(path);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public static ChunkTemplate build(World.Environment env) {
        if (env == World.Environment.NORMAL) {
            var template = ChunkTemplate.builder(1, 1, 1, 0, 0, 0);
            template.set(0, 0, 0, "minecraft:bedrock");
            return template.build();
        }
        var template = ChunkTemplate.builder(5, 6, 5, 2, 0, 2);
        String floor = env == World.Environment.NETHER ? "minecraft:netherrack" : "minecraft:end_stone";
        for (int x = 0; x < 5; x++) {
            for (int z = 0; z < 5; z++) {
                template.set(x, 0, z, floor);
            }
        }
        template.set(2, 0, 2, "minecraft:bedrock");
        if (env == World.Environment.THE_END) {
            template.set(4, 1, 4, "minecraft:end_portal");
        } else {
            for (int x = 0; x < 4; x++) {
                for (int y = 1; y <= 5; y++) {
                    boolean frame = x == 0 || x == 3 || y == 1 || y == 5;
                    template.set(x, y, 4, frame ? "minecraft:obsidian" : "minecraft:nether_portal[axis=x]");
                }
            }
        }
        return template.build();
    }
}
