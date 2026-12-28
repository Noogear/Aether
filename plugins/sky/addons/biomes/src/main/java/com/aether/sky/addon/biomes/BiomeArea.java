package com.aether.sky.addon.biomes;

import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;

record BiomeArea(int x, int z, int endX, int endZ) {
    static final int MAX_CHUNKS = 65_536;

    static BiomeArea select(Island.Area bounds, String[] args, int x, int z) {
        if (args.length < 2 || (!"area".equals(args[1]) && args.length != 2)) throw new SkyProblem("addons.biome-region");
        BiomeArea area = switch (args[1]) {
            case "island" -> island(bounds);
            case "chunk" -> chunk(x, z);
            case "area" -> custom(args);
            default -> throw new SkyProblem("addons.biome-region");
        };
        return area.clip(bounds);
    }

    static BiomeArea island(Island.Area bounds) {
        return new BiomeArea(bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ());
    }

    static BiomeArea chunk(int x, int z) {
        return new BiomeArea(x & ~15, z & ~15, x | 15, z | 15);
    }

    BiomeArea clip(Island.Area bounds) {
        int x1 = Math.max(x, bounds.minX()), z1 = Math.max(z, bounds.minZ());
        int x2 = Math.min(endX, bounds.maxX()), z2 = Math.min(endZ, bounds.maxZ());
        if (x1 > x2 || z1 > z2) throw new SkyProblem("addons.biome-region");
        return new BiomeArea(x1, z1, x2, z2);
    }

    static BiomeArea rectangle(int a, int b, int c, int d) {
        return new BiomeArea(Math.min(a, c) & ~3, Math.min(b, d) & ~3, Math.max(a, c) | 3, Math.max(b, d) | 3);
    }

    private static BiomeArea custom(String[] args) {
        if (args.length != 6) throw new SkyProblem("addons.biome-region");
        try {
            int a = Integer.parseInt(args[2]), b = Integer.parseInt(args[3]);
            int c = Integer.parseInt(args[4]), d = Integer.parseInt(args[5]);
            return rectangle(a, b, c, d);
        } catch (NumberFormatException invalid) {
            throw new SkyProblem("errors.invalid");
        }
    }

    int chunkCount() {
        long width = (endX >> 4) - (x >> 4) + 1L;
        long depth = (endZ >> 4) - (z >> 4) + 1L;
        if (width <= 0 || depth <= 0 || width * depth > MAX_CHUNKS) throw new SkyProblem("errors.volume");
        return (int) (width * depth);
    }
}
