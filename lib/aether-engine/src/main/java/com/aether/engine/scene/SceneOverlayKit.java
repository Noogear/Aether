package com.aether.engine.scene;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.ChunkTemplate;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

/** Builds viewer-local rotating surface models and 12-edge wireframe selection prisms. */
public final class SceneOverlayKit {
    private static final int PREVIEW_INTERVAL = 5;
    private final SceneEngine scenes;
    private final ShardedEventLoopGroup loops;
    private final PlayerSpatialService spatial;

    public SceneOverlayKit(SceneEngine scenes, ShardedEventLoopGroup loops, PlayerSpatialService spatial) {
        this.scenes = Objects.requireNonNull(scenes, "scenes");
        this.loops = Objects.requireNonNull(loops, "loops");
        this.spatial = Objects.requireNonNull(spatial, "spatial");
    }

    /** One replaceable overlay per owning session. Closing also invalidates unfinished previews. */
    public static final class Slot implements Registration {
        private @Nullable ResourceScope current;
        private boolean closed;

        public ResourceScope replace() {
            var next = new ResourceScope(error -> org.slf4j.LoggerFactory.getLogger(SceneOverlayKit.class)
                    .error("Overlay cleanup failed", error));
            swap(next, false);
            return next;
        }

        public synchronized boolean owns(ResourceScope scope) { return current == scope; }
        public void clear() { swap(null, false); }
        @Override public void close() { swap(null, true); }

        private void swap(@Nullable ResourceScope next, boolean retire) {
            ResourceScope previous;
            synchronized (this) {
                if (closed) {
                    if (next == null) return;
                    throw new IllegalStateException("Overlay slot retired");
                }
                closed = retire;
                previous = current;
                current = next;
            }
            if (previous != null) previous.close();
        }
    }

    public void preview(ResourceScope scope, UUID viewer, Location at, ChunkTemplate template, int ticks) {
        if (ticks < 1) throw new IllegalArgumentException("ticks must be positive");
        if (scope.isClosed()) return;
        List<SceneSpec> nodes = new ArrayList<>();
        Map<String, BlockData> palette = new HashMap<>();
        float scale = 2.2f / Math.max(template.sizeX(), Math.max(template.sizeY(), template.sizeZ()));
        var base = SceneSpec.DisplayTransform.DEFAULT_FIXED.withScale(new Vector3f(scale))
                .withInterpolation(PREVIEW_INTERVAL, PREVIEW_INTERVAL);
        for (int index : surface(template, 192)) {
            int x = index % template.sizeX();
            int z = index / template.sizeX() % template.sizeZ();
            int y = index / (template.sizeX() * template.sizeZ());
            BlockData state = palette.computeIfAbsent(template.stateAt(x, y, z), Bukkit::createBlockData);
            var translation = new Vector3f(x + 0.5f - template.sizeX() / 2f, y + 0.5f - template.sizeY() / 2f, z + 0.5f - template.sizeZ() / 2f);
            nodes.add(new SceneSpec.BlockNode(state, base.withTranslation(translation.mul(scale)), DisplayStyle.DEFAULT.withFullBright()));
        }
        double x = at.getX(), y = at.getY(), z = at.getZ();
        SceneHandle scene = scenes.spawn(at.getWorld(), x, y, z, 0, 0, nodes,
                SceneOptions.DEFAULT.withOwner(viewer).withViewRadius(12)
                        .withVisibilityFilter(player -> player.getUniqueId().equals(viewer)));
        track(scope, viewer, scene, ticks, PREVIEW_INTERVAL, new Runnable() {
            private int yaw;
            @Override public void run() {
                yaw = (yaw + PREVIEW_INTERVAL) % 360;
                scene.move(x, y, z, yaw, 0);
            }
        });
    }

    private void track(ResourceScope scope, UUID viewer, SceneHandle scene, int ticks, int period, @Nullable Runnable frame) {
        scope.own(scene);
        long deadline = System.nanoTime() + ticks * 50_000_000L;
        var loop = loops.shardFor(viewer);
        boolean accepted = loop.tryStart(() -> {
            if (scope.isClosed()) return;
            scope.own(loop.registerTick(period, () -> {
                if (scope.isClosed()) return;
                if (!scene.isAlive() || !spatial.isTracked(viewer) || System.nanoTime() - deadline >= 0) scope.close();
                else if (frame != null) frame.run();
            }));
        }, scope::close);
        if (!accepted) throw new RejectedExecutionException("Overlay shard stopped");
    }

    static int[] surface(ChunkTemplate template, int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit must be >= 1: " + limit);
        int sx = template.sizeX(), sy = template.sizeY(), sz = template.sizeZ();
        it.unimi.dsi.fastutil.ints.IntArrayList exposed = new it.unimi.dsi.fastutil.ints.IntArrayList();
        for (int y = sy - 1; y >= 0; y--) {
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    if (empty(template, x, y, z) || enclosed(template, x, y, z)) continue;
                    exposed.add((y * sz + z) * sx + x);
                }
            }
        }
        if (exposed.size() <= limit) return exposed.toIntArray();
        return downsampleVoxels(exposed, sx, sy, sz, limit);
    }

    private static int[] downsampleVoxels(
            it.unimi.dsi.fastutil.ints.IntArrayList exposed, int sx, int sy, int sz, int limit
    ) {
        var cells = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(Math.min(limit, exposed.size()));
        var chosen = new it.unimi.dsi.fastutil.ints.IntArrayList(limit);
        int maxDim = Math.max(2, Math.max(sy, Math.max(sx, sz)));
        int startStep = Math.min(maxDim, Math.max(2, (int) Math.ceil(Math.sqrt((double) exposed.size() / limit))));
        for (int step = startStep; step <= maxDim; step++) {
            cells.clear();
            chosen.clear();
            for (int i = 0, n = exposed.size(); i < n; i++) {
                int idx = exposed.getInt(i);
                long key = ((((long) (idx / (sx * sz) / step)) & 0xFFFFFL) << 40)
                        | ((((long) (idx / sx % sz / step)) & 0xFFFFFL) << 20)
                        | (((long) (idx % sx / step)) & 0xFFFFFL);
                if (cells.add(key)) chosen.add(idx);
            }
            if (chosen.size() <= limit) break;
        }
        if (chosen.size() > limit) return java.util.Arrays.copyOf(chosen.toIntArray(), limit);
        if (chosen.size() == limit) return chosen.toIntArray();
        return fillRemaining(exposed, chosen, limit);
    }

    private static int[] fillRemaining(
            it.unimi.dsi.fastutil.ints.IntArrayList exposed, it.unimi.dsi.fastutil.ints.IntArrayList chosen, int limit
    ) {
        var picked = new it.unimi.dsi.fastutil.ints.IntOpenHashSet(limit);
        for (int i = 0, n = chosen.size(); i < n; i++) picked.add(chosen.getInt(i));
        int total = exposed.size();
        for (int i = 0; i < limit && chosen.size() < limit; i++) {
            int idx = exposed.getInt((int) ((long) i * total / limit));
            if (picked.add(idx)) chosen.add(idx);
        }
        return chosen.toIntArray();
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

    public void selection(Slot slot, UUID viewer, World world, RegionBox box, int ticks) {
        selection(slot, viewer, world, box, ticks, Material.LIGHT_BLUE_CONCRETE, 0x55FFFF, true);
    }

    public void selection(Slot slot, UUID viewer, World world, RegionBox box, int ticks,
                          Material material, int glowColor, boolean wireframe) {
        if (ticks < 1) throw new IllegalArgumentException("ticks must be positive");
        int minY = Math.max(world.getMinHeight(), box.minY());
        int maxY = Math.min(world.getMaxHeight() - 1, box.maxY());
        if (maxY < minY) {
            throw new IllegalArgumentException("Selection Y range [" + box.minY() + ", " + box.maxY()
                    + "] outside world [" + world.getMinHeight() + ", " + (world.getMaxHeight() - 1) + "]");
        }
        var size = new Vector3f(box.maxX() - box.minX() + 1, maxY - minY + 1, box.maxZ() - box.minZ() + 1);
        BlockData block = material.createBlockData();
        var style = DisplayStyle.DEFAULT.withFullBright().withGlowing(true).withGlowColor(glowColor);
        List<SceneSpec> nodes = wireframe ? wireframeNodes(size, block, style) : faceNodes(size, block, style);
        var scope = slot.replace();
        SceneHandle handle = scenes.spawn(world, box.minX() + size.x / 2, minY + size.y / 2,
                box.minZ() + size.z / 2, 0, 0, nodes,
                SceneOptions.DEFAULT.withOwner(viewer).withViewRadius(size.length() + 32)
                        .withVisibilityFilter(player -> player.getUniqueId().equals(viewer)));
        track(scope, viewer, handle, ticks, 20, null);
    }

    private static List<SceneSpec> wireframeNodes(Vector3f size, BlockData block, DisplayStyle style) {
        List<SceneSpec> nodes = new ArrayList<>(12);
        float t = 0.08f;
        for (int axis = 0; axis < 3; axis++) {
            int a = (axis + 1) % 3, b = (axis + 2) % 3;
            var scale = new Vector3f(t, t, t).setComponent(axis, size.get(axis));
            for (int sa = 0; sa <= 1; sa++) {
                for (int sb = 0; sb <= 1; sb++) {
                    var origin = new Vector3f(size).mul(-0.5f);
                    origin.setComponent(a, origin.get(a) + sa * size.get(a));
                    origin.setComponent(b, origin.get(b) + sb * size.get(b));
                    nodes.add(new SceneSpec.BlockNode(block,
                            SceneSpec.DisplayTransform.DEFAULT_FIXED.withTranslation(origin).withScale(scale), style));
                }
            }
        }
        return nodes;
    }

    private static List<SceneSpec> faceNodes(Vector3f size, BlockData block, DisplayStyle style) {
        List<SceneSpec> nodes = new ArrayList<>(6);
        for (int axis = 0; axis < 3; axis++) {
            for (int side = 0; side <= 1; side++) {
                var scale = new Vector3f(size).setComponent(axis, 0.035f);
                var origin = new Vector3f(size).mul(-0.5f);
                origin.setComponent(axis, origin.get(axis) + side * size.get(axis));
                nodes.add(new SceneSpec.BlockNode(block,
                        SceneSpec.DisplayTransform.DEFAULT_FIXED.withTranslation(origin).withScale(scale), style));
            }
        }
        return nodes;
    }
}
