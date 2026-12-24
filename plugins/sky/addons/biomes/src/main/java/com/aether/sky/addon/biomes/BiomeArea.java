package com.aether.sky.addon.biomes;

import com.aether.core.spatial.PackedPos;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;

record BiomeArea(int x, int z, int endX, int endZ) {
    static BiomeArea select(Island.Area bounds, String[] args, int x, int z) {
        BiomeArea area = switch (args[1]) {
            case "island" -> new BiomeArea(bounds.minX(), bounds.minZ(), bounds.maxX(), bounds.maxZ());
            case "chunk" -> new BiomeArea(x & ~15, z & ~15, x | 15, z | 15);
            case "area" -> custom(args);
            default -> throw new SkyProblem("addons.biome-region");
        };
        if (!bounds.contains(area.x, area.z) || !bounds.contains(area.endX, area.endZ)) throw new SkyProblem("addons.biome-region");
        return area;
    }

    private static BiomeArea custom(String[] args) {
        if (args.length < 6) throw new SkyProblem("addons.biome-region");
        try {
            int a = Integer.parseInt(args[2]), b = Integer.parseInt(args[3]);
            int c = Integer.parseInt(args[4]), d = Integer.parseInt(args[5]);
            return new BiomeArea(Math.min(a, c) & ~3, Math.min(b, d) & ~3, Math.max(a, c) | 3, Math.max(b, d) | 3);
        } catch (NumberFormatException invalid) {
            throw new SkyProblem("errors.invalid");
        }
    }

    long[] chunks() {
        int cx0 = x >> 4, cx1 = endX >> 4, cz0 = z >> 4, cz1 = endZ >> 4;
        int width = cx1 - cx0 + 1;
        int depth = cz1 - cz0 + 1;
        if ((long) width * depth > 65536) throw new SkyProblem("errors.volume");
        long[] result = new long[width * depth];
        int idx = 0;
        for (int cz = cz0; cz <= cz1; cz++) {
            for (int cx = cx0; cx <= cx1; cx++) {
                result[idx++] = PackedPos.packChunk(cx, cz);
            }
        }
        return result;
    }
}
