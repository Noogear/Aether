package com.aether.engine.scene;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.ChunkTemplate;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Builds viewer-local rotating surface models and six translucent selection faces. */
public final class SceneOverlayKit {
    private final SceneEngine scenes;
    private final ShardedEventLoopGroup loops;

    public SceneOverlayKit(SceneEngine scenes, ShardedEventLoopGroup loops) {
        this.scenes = scenes;
        this.loops = loops;
    }

    public Registration preview(UUID viewer, Location at, ChunkTemplate template) {
        List<SceneSpec> nodes = new ArrayList<>();
        Map<String, BlockData> palette = new HashMap<>();
        float scale = 2.2f / Math.max(template.sizeX(), Math.max(template.sizeY(), template.sizeZ()));
        var base = SceneSpec.DisplayTransform.DEFAULT_FIXED.withScale(new Vector3f(scale)).withInterpolation(5, 5);
        int[] surface = surface(template, 192);
        for (int index : surface) {
            int x = index % template.sizeX();
            int z = index / template.sizeX() % template.sizeZ();
            int y = index / (template.sizeX() * template.sizeZ());
            BlockData state = palette.computeIfAbsent(template.stateAt(x, y, z), Bukkit::createBlockData);
            var translation = new Vector3f(x - template.sizeX() / 2f, y - template.sizeY() / 2f, z - template.sizeZ() / 2f);
            nodes.add(new SceneSpec.BlockNode(state, base.withTranslation(translation.mul(scale)), DisplayStyle.DEFAULT.withFullBright()));
        }
        double x = at.getX(), y = at.getY(), z = at.getZ();
        SceneHandle scene = scenes.spawnOwned(viewer, at.getWorld(), x, y, z, 0, 0, nodes, 12,
                player -> player.getUniqueId().equals(viewer));
        Registration tick = loops.registerTick(viewer, new Runnable() {
            private int frame;
            @Override public void run() {
                if (++frame % 5 == 0 && scene.isAlive()) scene.move(x, y, z, frame % 360, 0);
            }
        });
        return () -> {
            tick.close();
            scene.close();
        };
    }

    static int[] surface(ChunkTemplate template, int limit) {
        int[] samples = new int[limit];
        int count = 0, index = 0;
        var random = new java.util.SplittableRandom(0);
        for (int y = 0; y < template.sizeY(); y++) {
            for (int z = 0; z < template.sizeZ(); z++) {
                for (int x = 0; x < template.sizeX(); x++, index++) {
                    if (empty(template, x, y, z)) continue;
                    if (enclosed(template, x, y, z)) continue;
                    int slot = count < limit ? count : random.nextInt(count + 1);
                    if (slot < limit) samples[slot] = index;
                    count++;
                }
            }
        }
        return java.util.Arrays.copyOf(samples, Math.min(count, limit));
    }

    private static boolean enclosed(ChunkTemplate t, int x, int y, int z) {
        return !empty(t, x - 1, y, z) && !empty(t, x + 1, y, z)
                && !empty(t, x, y - 1, z) && !empty(t, x, y + 1, z)
                && !empty(t, x, y, z - 1) && !empty(t, x, y, z + 1);
    }

    private static boolean empty(ChunkTemplate t, int x, int y, int z) {
        if (x < 0 || y < 0 || z < 0 || x >= t.sizeX() || y >= t.sizeY() || z >= t.sizeZ()) return true;
        return switch (t.stateAt(x, y, z)) {
            case "minecraft:air", "minecraft:void_air", "minecraft:cave_air", "air" -> true;
            default -> false;
        };
    }

    public SceneHandle selection(UUID viewer, org.bukkit.World world, RegionBox box) {
        List<SceneSpec> nodes = new ArrayList<>(6);
        var size = new Vector3f(box.maxX() - box.minX() + 1, box.maxY() - box.minY() + 1, box.maxZ() - box.minZ() + 1);
        BlockData glass = Material.LIGHT_BLUE_STAINED_GLASS.createBlockData();
        var style = DisplayStyle.DEFAULT.withFullBright().withGlowing(true).withGlowColor(0x55ffff);
        for (int axis = 0; axis < 3; axis++) {
            for (int side = 0; side <= 1; side++) {
                var scale = new Vector3f(size).setComponent(axis, 0.035f);
                var origin = new Vector3f(size).mul(-0.5f);
                origin.setComponent(axis, origin.get(axis) + side * size.get(axis));
                var transform = SceneSpec.DisplayTransform.DEFAULT_FIXED.withTranslation(origin).withScale(scale);
                nodes.add(new SceneSpec.BlockNode(glass, transform, style));
            }
        }
        return scenes.spawnOwned(viewer, world, box.minX() + size.x / 2, box.minY() + size.y / 2,
                box.minZ() + size.z / 2, 0, 0, nodes, size.length() + 32, player -> player.getUniqueId().equals(viewer));
    }
}
