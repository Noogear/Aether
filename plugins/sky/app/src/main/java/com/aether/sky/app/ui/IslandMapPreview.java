package com.aether.sky.app.ui;

import com.aether.engine.spatial.PlayerPose;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.ui.menu.CartographyPreview;
import com.aether.engine.ui.menu.CartographyPreview.Canvas;
import com.aether.sky.api.Island;
import com.aether.sky.app.runtime.SkyRuntime;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** North-up map of the member island. Uses directory geometry without reading or loading chunks. */
final class IslandMapPreview implements CartographyPreview.Renderer {
    static final byte SEA = 49, LAND = 6, GRID = 5, BOUNDARY = 22, CENTER = 122, DOT = 18;
    private static final int PAD = 8;
    private static final int HIDDEN = -8;

    private final SkyRuntime sky;
    private final PlayerSpatialService spatial;
    private final UUID viewer;
    private final UUID island;
    private final PlayerPose pose = new PlayerPose();
    private int size = -1;
    private int width;
    private int panX, panZ;
    private int markerX = HIDDEN, markerZ = HIDDEN;

    static void open(SkyRuntime sky, Player viewer) {
        var island = sky.access.requireMembership(viewer);
        CartographyPreview.openCartographyPreview(sky.plugin, viewer,
                sky.message("addons.map-title", island.displayName()), sky.message("addons.map-in"),
                sky.message("addons.map-out"), new IslandMapPreview(sky, viewer.getUniqueId(), island.id()));
    }

    private IslandMapPreview(SkyRuntime sky, UUID viewer, UUID island) {
        this.sky = sky;
        this.viewer = viewer;
        this.island = island;
        this.spatial = sky.plugin.get(PlayerSpatialService.class);
    }

    @Override public void draw(Canvas canvas, int zoom) {
        var current = sky.member(viewer);
        var area = current != null && island.equals(current.id()) ? current.area() : null;
        int span = (128 - 2 * PAD) * zoom;
        boolean onMap = area != null && located(area);
        int x = onMap ? project(pose.x(), area.minX(), area.diameter(), span) : HIDDEN;
        int z = onMap ? project(pose.z(), area.minZ(), area.diameter(), span) : HIDDEN;
        move(canvas, area, span, x, z);
    }

    private boolean located(Island.Area area) {
        if (!spatial.readPose(viewer, pose)) return false;
        var world = pose.worldId();
        return world != null && sky.worldDirectory.managed(world) && area.containsChunk(pose.chunkX(), pose.chunkZ());
    }

    private void move(Canvas canvas, Island.@Nullable Area area, int span, int x, int z) {
        int chunks = area == null ? 0 : area.sizeChunks();
        int dx = pan(x, span), dz = pan(z, span);
        if (size != chunks || width != span || dx != panX || dz != panZ) {
            size = chunks;
            width = span;
            panX = dx;
            panZ = dz;
            for (int row = 0; row < 128; row++) {
                for (int col = 0; col < 128; col++) restore(canvas, col, row);
            }
        } else {
            if (markerX == x && markerZ == z) return;
            if (markerX >= 0) marker(canvas, false);
        }
        markerX = x;
        markerZ = z;
        if (x >= 0) marker(canvas, true);
    }

    private void marker(Canvas canvas, boolean paint) {
        int col = markerX + PAD - panX, row = markerZ + PAD - panZ;
        for (int y = row - 1; y <= row + 1; y++) {
            for (int x = col - 1; x <= col + 1; x++) {
                if (paint) canvas.pixel(x, y, DOT);
                else restore(canvas, x, y);
            }
        }
    }

    private void restore(Canvas canvas, int x, int z) {
        canvas.pixel(x, z, background(x + panX - PAD, z + panZ - PAD, width, size));
    }

    static int project(double coordinate, int minimum, int diameter, int span) {
        // Subtracting a negative minimum can round the last in-bounds double to the upper grid edge.
        return Math.clamp((int) ((coordinate - minimum) * span / diameter), 0, span - 1);
    }

    static int pan(int point, int span) {
        int range = span - (128 - 2 * PAD);
        return point < 0 ? range / 2 : Math.clamp(((point + 8) & ~15) - 56, 0, range);
    }

    static byte background(int x, int z, int span, int chunks) {
        if (chunks == 0 || (x | z) < 0 || x >= span || z >= span) return SEA;
        if (onBoundary(x, span) || onBoundary(z, span)) return BOUNDARY;
        if (center(Math.abs(x - span / 2), Math.abs(z - span / 2))) return CENTER;
        if (chunks <= span / 4 && ((x * chunks) % span < chunks || (z * chunks) % span < chunks)) return GRID;
        return LAND;
    }

    private static boolean onBoundary(int offset, int span) { return offset == 0 || offset == span - 1; }

    private static boolean center(int dx, int dz) { return dx + dz <= 4 && (dx <= 1 || dz <= 1); }
}
