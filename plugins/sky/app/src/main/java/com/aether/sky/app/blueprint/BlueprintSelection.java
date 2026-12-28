package com.aether.sky.app.blueprint;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.runtime.AetherPlugin;
import com.aether.engine.scene.SceneOverlayKit;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.sky.app.blueprint.BlueprintGeometry.Point;
import com.aether.sky.app.blueprint.SchematicCommand.Action;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

/** Player-owned editing points. Session retirement releases both display and particle subscriptions. */
final class BlueprintSelection {
    final SceneOverlayKit.Slot overlay = new SceneOverlayKit.Slot();
    private @Nullable UUID world;
    private @Nullable Point first;
    private @Nullable Point second;
    private @Nullable Point origin;

    void mark(UUID worldId, Action action, Point point) {
        if (!worldId.equals(world)) {
            first = null;
            second = null;
            origin = null;
            overlay.clear();
            world = worldId;
        }
        switch (action) {
            case POS1 -> first = point;
            case POS2 -> second = point;
            case ORIGIN -> origin = point;
            default -> throw new IllegalArgumentException("Expected selection action");
        }
    }

    @Nullable RegionBox box(UUID worldId) {
        if (!worldId.equals(world) || first == null || second == null) return null;
        return new RegionBox(first.x(), first.y(), first.z(), second.x(), second.y(), second.z());
    }

    Point origin(RegionBox box) {
        if (origin != null) return origin;
        return new Point(box.minX() + (box.maxX() - box.minX() + 1) / 2, box.minY(),
                box.minZ() + (box.maxZ() - box.minZ() + 1) / 2);
    }

    void display(AetherPlugin plugin, UUID viewer, World world, RegionBox box, boolean glass) {
        overlay.clear();
        int width = box.maxX() - box.minX() + 1, depth = box.maxZ() - box.minZ() + 1;
        int height = box.maxY() - box.minY() + 1;
        BlueprintGeometry.checkSize(width, height, depth);
        BlueprintGeometry.checkWindow(box, world.getMinHeight(), world.getMaxHeight() - 1);
        if (glass && Math.max(width, depth) <= 256 && height <= 256) {
            try {
                plugin.get(SceneOverlayKit.class).selection(overlay, viewer, world, box, Integer.MAX_VALUE,
                        Material.LIGHT_BLUE_STAINED_GLASS, 0x55FFFF, false);
                return;
            } catch (RuntimeException ex) {
                plugin.getSLF4JLogger().warn("Cannot show blueprint selection as glass to {}", viewer, ex);
            }
        }
        particles(plugin, viewer, world.getUID(), box);
    }

    private void particles(AetherPlugin plugin, UUID viewer, UUID worldId, RegionBox box) {
        var scope = overlay.replace();
        var fx = plugin.get(ParticleFx.class);
        var spark = ParticleFx.ParticleSpec.of(Particle.END_ROD);
        Predicate<Player> audience = p -> p.getUniqueId().equals(viewer);
        var edges = edges(box);
        Runnable frame = () -> {
            if (scope.isClosed()) return;
            for (var e : edges) {
                var a = e.from;
                var b = e.to;
                fx.lineAsync(worldId, a.x(), a.y(), a.z(), b.x(), b.y(), b.z(), e.steps, spark, audience);
            }
        };
        frame.run();
        scope.own(plugin.get(ShardedEventLoopGroup.class).registerTick(viewer, 20, frame));
    }

    record Edge(Point from, Point to, int steps) {}

    static List<Edge> edges(RegionBox box) {
        List<Edge> edges = new ArrayList<>(12);
        int[] span = {box.maxX() - box.minX() + 1, box.maxY() - box.minY() + 1, box.maxZ() - box.minZ() + 1};
        for (int corner = 0; corner < 8; corner++) {
            int x = box.minX() + (corner & 1) * span[0];
            int y = box.minY() + (corner >> 1 & 1) * span[1];
            int z = box.minZ() + (corner >> 2 & 1) * span[2];
            var start = new Point(x, y, z);
            for (int axis = 0; axis < 3; axis++) {
                int size = span[axis];
                boolean forward = (corner & (1 << axis)) == 0;
                if (!forward && size <= 96) continue;
                int step = size <= 96 ? size : forward ? 32 : -32;
                var end = new Point(x + (axis == 0 ? step : 0), y + (axis == 1 ? step : 0),
                        z + (axis == 2 ? step : 0));
                edges.add(new Edge(start, end, Math.min(16, size + 1)));
            }
        }
        return edges;
    }
}
