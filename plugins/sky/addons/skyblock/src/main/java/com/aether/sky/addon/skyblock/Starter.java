package com.aether.sky.addon.skyblock;

import com.aether.engine.world.ChunkTemplate;
import com.aether.engine.world.ChunkTemplateImporters;
import org.bukkit.World;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

final class Starter {
    private Starter() {}

    static ChunkTemplate load(Path path, World.Environment env) {
        try {
            if (!Files.isRegularFile(path)) {
                Files.createDirectories(path.getParent());
                build(env).saveToFile(path);
            }
            return ChunkTemplate.loadFromFile(path);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    static ChunkTemplate build(World.Environment env) {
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
        template.setBlockEntityNbt(5, 3, 3, ChunkTemplateImporters.chest(List.of("minecraft:ice", "minecraft:lava_bucket",
                "minecraft:wheat_seeds", "minecraft:oak_sapling", "minecraft:ice", "minecraft:melon_slice")));
        return template.build();
    }

    private static void returnGate(ChunkTemplate.Builder t, World.Environment env) {
        if (env == World.Environment.THE_END) {
            t.set(3, 2, 5, "minecraft:end_portal");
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
            for (int x = 0; x < 5; x++) {
                for (int z = 0; z < 5; z++) {
                    if (Math.abs(x - 2) + Math.abs(z - 2) <= (y == 9 ? 1 : 3)) {
                        template.set(x, y, z, "minecraft:oak_leaves[persistent=false,distance=1]");
                    }
                }
            }
        }
        for (int y = 3; y <= 7; y++) template.set(2, y, 2, "minecraft:oak_log");
    }
}
