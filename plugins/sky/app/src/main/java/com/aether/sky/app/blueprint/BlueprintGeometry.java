package com.aether.sky.app.blueprint;

import com.aether.engine.world.BlockEditBatch;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.ChunkTemplate;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import org.jspecify.annotations.Nullable;

/** Computes an inclusive write window without changing template-local entity or biome coordinates. */
record BlueprintGeometry(ChunkTemplate source, int x, int y, int z, RegionBox window) {
    record Point(int x, int y, int z) {}
    record Limit(Island.@Nullable Area area, int minY, int maxY, boolean clip) {}

    static void checkSize(ChunkTemplate t) {
        checkSize(t.sizeX(), t.sizeY(), t.sizeZ());
    }

    static void checkSize(int width, int height, int depth) {
        if (width < 1 || height < 1 || depth < 1 || (long) width * depth > 1_048_576L / height
                || ((width + 15) >> 4) * ((depth + 15) >> 4) > 4096) {
            throw new SkyProblem("errors.volume");
        }
    }

    static void checkWindow(RegionBox box, int minY, int maxY) {
        if (box.minY() < minY || box.maxY() > maxY) throw new SkyProblem("errors.bounds");
        long columns = (long) (box.maxX() >> 4) - (box.minX() >> 4) + 1;
        long rows = (long) (box.maxZ() >> 4) - (box.minZ() >> 4) + 1;
        if (columns * rows > 4096) throw new SkyProblem("errors.volume");
    }

    static BlueprintGeometry fit(ChunkTemplate t, Point target, Limit limit, boolean bedrock) {
        checkSize(t);
        var origin = origin(t, bedrock);
        int x = Math.subtractExact(target.x, origin.x);
        int y = Math.subtractExact(target.y, origin.y);
        int z = Math.subtractExact(target.z, origin.z);
        int maxX = Math.addExact(x, t.sizeX() - 1);
        int maxY = Math.addExact(y, t.sizeY() - 1);
        int maxZ = Math.addExact(z, t.sizeZ() - 1);
        var area = limit.area;
        int x1 = Math.max(x, area == null ? -29_999_984 : area.minX());
        int z1 = Math.max(z, area == null ? -29_999_984 : area.minZ());
        int y1 = Math.max(y, limit.minY);
        int x2 = Math.min(maxX, area == null ? 29_999_983 : area.maxX());
        int z2 = Math.min(maxZ, area == null ? 29_999_983 : area.maxZ());
        int y2 = Math.min(maxY, limit.maxY);
        if (x2 < x1 || y2 < y1 || z2 < z1) throw new SkyProblem("errors.bounds");
        var window = new RegionBox(x1, y1, z1, x2, y2, z2);
        if (!limit.clip && !window.equals(new RegionBox(x, y, z, maxX, maxY, maxZ))) throw new SkyProblem("errors.bounds");
        checkWindow(window, limit.minY, limit.maxY);
        return new BlueprintGeometry(t, x, y, z, window);
    }

    private static Point origin(ChunkTemplate t, boolean bedrock) {
        if (bedrock) {
            for (int i = 0; i < t.volume(); i++) {
                int x = i % t.sizeX(), y = i / (t.sizeX() * t.sizeZ()), z = i / t.sizeX() % t.sizeZ();
                if ("minecraft:bedrock".equals(t.stateAt(x, y, z))) return new Point(x, y, z);
            }
        }
        return new Point(t.originX(), t.originY(), t.originZ());
    }

    boolean contains(double px, double py, double pz) {
        return px >= window.minX() && py >= window.minY() && pz >= window.minZ()
                && px < window.maxX() + 1.0 && py < window.maxY() + 1.0 && pz < window.maxZ() + 1.0;
    }

    int index(int wx, int wy, int wz) {
        return ((wy - y) * source.sizeZ() + wz - z) * source.sizeX() + wx - x;
    }

    BlockEditBatch batch(boolean ignoreAir) {
        var local = new RegionBox(window.minX() - x, window.minY() - y, window.minZ() - z,
                window.maxX() - x, window.maxY() - y, window.maxZ() - z);
        return source.toEditBatchWindow(x, y, z, local, ignoreAir);
    }
}
