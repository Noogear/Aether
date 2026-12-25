package com.aether.engine.scene;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.ChunkTemplate;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/** Builds viewer-local rotating surface models and 12-edge wireframe selection prisms. */
public final class SceneOverlayKit {
    private final SceneEngine scenes;
    private final ShardedEventLoopGroup loops;
    private final @Nullable PlayerSpatialService spatial;

    public SceneOverlayKit(SceneEngine scenes, ShardedEventLoopGroup loops) {
        this(scenes, loops, null);
    }

    public SceneOverlayKit(SceneEngine scenes, ShardedEventLoopGroup loops, @Nullable PlayerSpatialService spatial) {
        this.scenes = scenes;
        this.loops = loops;
        this.spatial = spatial;
    }

    private boolean isViewerGone(UUID viewer) {
        return spatial != null ? !spatial.isTracked(viewer) : Bukkit.getPlayer(viewer) == null;
    }

    public Registration preview(UUID viewer, Location at, ChunkTemplate template) {
        List<SceneSpec> nodes = new ArrayList<>();
        Map<String, BlockData> palette = new HashMap<>();
        BlockData fallback = Material.STONE.createBlockData();
        float scale = 2.2f / Math.max(template.sizeX(), Math.max(template.sizeY(), template.sizeZ()));
        var base = SceneSpec.DisplayTransform.DEFAULT_FIXED.withScale(new Vector3f(scale)).withInterpolation(5, 5);
        for (int index : surface(template, 192)) {
            int x = index % template.sizeX();
            int z = index / template.sizeX() % template.sizeZ();
            int y = index / (template.sizeX() * template.sizeZ());
            BlockData state = palette.computeIfAbsent(template.stateAt(x, y, z), s -> safeBlockData(s, fallback));
            var translation = new Vector3f(x + 0.5f - template.sizeX() / 2f, y + 0.5f - template.sizeY() / 2f, z + 0.5f - template.sizeZ() / 2f);
            nodes.add(new SceneSpec.BlockNode(state, base.withTranslation(translation.mul(scale)), DisplayStyle.DEFAULT.withFullBright()));
        }
        double x = at.getX(), y = at.getY(), z = at.getZ();
        SceneHandle scene = scenes.spawnOwned(viewer, at.getWorld(), x, y, z, 0, 0, nodes, 12,
                player -> player.getUniqueId().equals(viewer));
        AtomicBoolean closed = new AtomicBoolean();
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        Runnable stop = () -> {
            if (!closed.compareAndSet(false, true)) return;
            Registration r = ref.getAndSet(null);
            if (r != null) r.close();
            scene.close();
        };
        Registration tick = loops.registerTick(viewer, new Runnable() {
            private int frame;
            @Override public void run() {
                if (closed.get() || !scene.isAlive() || isViewerGone(viewer)) {
                    stop.run();
                    return;
                }
                if (++frame % 5 == 0) scene.move(x, y, z, frame % 360, 0);
            }
        });
        ref.set(tick);
        if (closed.get() && ref.compareAndSet(tick, null)) tick.close();
        return stop::run;
    }

    private static BlockData safeBlockData(String raw, BlockData fallback) {
        try {
            return Bukkit.createBlockData(raw);
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    static int[] surface(ChunkTemplate template, int limit) {
        if (limit <= 0) return new int[0];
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

    public SceneHandle selection(UUID viewer, World world, RegionBox box) {
        return selection(viewer, world, box, Material.LIGHT_BLUE_CONCRETE, 0x55FFFF, true);
    }

    public SceneHandle selection(
            UUID viewer, World world, RegionBox box, Material material, int glowColor, boolean wireframe
    ) {
        int minY = Math.max(world.getMinHeight(), box.minY());
        int maxY = Math.min(world.getMaxHeight() - 1, box.maxY());
        var size = new Vector3f(box.maxX() - box.minX() + 1, Math.max(1, maxY - minY + 1), box.maxZ() - box.minZ() + 1);
        BlockData block = material.createBlockData();
        var style = DisplayStyle.DEFAULT.withFullBright().withGlowing(true).withGlowColor(glowColor);
        List<SceneSpec> nodes = wireframe ? wireframeNodes(size, block, style) : faceNodes(size, block, style);
        SceneHandle handle = scenes.spawnOwned(viewer, world, box.minX() + size.x / 2, minY + size.y / 2,
                box.minZ() + size.z / 2, 0, 0, nodes, size.length() + 32, player -> player.getUniqueId().equals(viewer));
        AtomicBoolean closed = new AtomicBoolean();
        AtomicReference<@Nullable Registration> ref = new AtomicReference<>();
        Runnable stop = () -> {
            if (!closed.compareAndSet(false, true)) return;
            Registration r = ref.getAndSet(null);
            if (r != null) r.close();
            handle.close();
        };
        Registration watch = loops.registerTick(viewer, new Runnable() {
            private int ticks;
            @Override public void run() {
                if (++ticks % 20 != 0) return;
                if (closed.get() || !handle.isAlive() || isViewerGone(viewer)) stop.run();
            }
        });
        ref.set(watch);
        if (closed.get() && ref.compareAndSet(watch, null)) watch.close();
        return new ClosingSceneHandle(handle, stop);
    }

    private record ClosingSceneHandle(SceneHandle delegate, Runnable onClose) implements SceneHandle {
        @Override public World world() { return delegate.world(); }
        @Override public double x() { return delegate.x(); }
        @Override public double y() { return delegate.y(); }
        @Override public double z() { return delegate.z(); }
        @Override public float yaw() { return delegate.yaw(); }
        @Override public float pitch() { return delegate.pitch(); }
        @Override public float headYaw() { return delegate.headYaw(); }
        @Override public int nodeCount() { return delegate.nodeCount(); }
        @Override public int[] entityIds() { return delegate.entityIds(); }
        @Override public boolean acceptsInteraction(UUID v, int id) { return delegate.acceptsInteraction(v, id); }
        @Override public int viewerCount() { return delegate.viewerCount(); }
        @Override public Set<UUID> viewerIds() { return delegate.viewerIds(); }
        @Override public boolean isAlive() { return delegate.isAlive(); }
        @Override public void move(double x, double y, double z, float yaw, float pitch) { delegate.move(x, y, z, yaw, pitch); }
        @Override public void move(double x, double y, double z, float b, float p, float h) { delegate.move(x, y, z, b, p, h); }
        @Override public void rotateHead(float headYaw) { delegate.rotateHead(headYaw); }
        @Override public void updateNode(int i, SceneSpec s) { delegate.updateNode(i, s); }
        @Override public void morphNodes(List<SceneSpec> n) { delegate.morphNodes(n); }
        @Override public void morphKeyedNodes(List<SceneNodeMorpher.KeyedSpec> n) { delegate.morphKeyedNodes(n); }
        @Override public CullingPolicy cullingPolicy() { return delegate.cullingPolicy(); }
        @Override public void setCullingPolicy(CullingPolicy p) { delegate.setCullingPolicy(p); }
        @Override public void updateAndAct(int i, SceneSpec s, SceneAction... a) { delegate.updateAndAct(i, s, a); }
        @Override public void triggerAction(int i, SceneAction a) { delegate.triggerAction(i, a); }
        @Override public void triggerActions(int i, List<SceneAction> a) { delegate.triggerActions(i, a); }
        @Override public void mountNodes(int v, int... p) { delegate.mountNodes(v, p); }
        @Override public void mountOnExternalEntity(int v, int... n) { delegate.mountOnExternalEntity(v, n); }
        @Override public void unmountFromExternalEntity() { delegate.unmountFromExternalEntity(); }
        @Override public int externalVehicleEntityId() { return delegate.externalVehicleEntityId(); }
        @Override public void moveNode(int i, double x, double y, double z) { delegate.moveNode(i, x, y, z); }
        @Override public void resetNodeToAnchor(int i) { delegate.resetNodeToAnchor(i); }
        @Override public void setNodeVisible(int i, boolean v) { delegate.setNodeVisible(i, v); }
        @Override public boolean isNodeVisible(int i) { return delegate.isNodeVisible(i); }
        @Override public void emitParticle(double x, double y, double z, ParticleFx.ParticleSpec s, ParticleFx.BurstStyle b) { delegate.emitParticle(x, y, z, s, b); }
        @Override public void emitSound(double x, double y, double z, Sound s) { delegate.emitSound(x, y, z, s); }
        @Override public void setVisibilityFilter(@Nullable Predicate<Player> f) { delegate.setVisibilityFilter(f); }
        @Override public void refreshVisibility() { delegate.refreshVisibility(); }
        @Override public void close() { onClose.run(); }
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
