package com.aether.sky.addon.decor;

import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.scene.ActorAppearance.MannequinStyle;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneOptions;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinService;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.bukkit.Location;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.inventory.EquipmentSlot;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Manages lazy per-island hologram/NPC spawning and idle despawn sweeps. */
final class DecorScenes implements Listener {
    private record LiveDecor(SceneHandle handle, int viewRange) {}

    private final DecorPlugin plugin;
    private final SkyService sky;
    private final Map<UUID, Map<UUID, DecorPlugin.Element>> elements;
    private final Supplier<DecorPlugin.Config> configSupplier;
    private final Map<UUID, LiveDecor> scenes = new ConcurrentHashMap<>();
    private final Set<UUID> spawnedIslands = ConcurrentHashMap.newKeySet();
    private final Object2IntOpenHashMap<UUID> emptySweeps = new Object2IntOpenHashMap<>();
    private volatile boolean closed;

    DecorScenes(
            DecorPlugin plugin, SkyService sky,
            Map<UUID, Map<UUID, DecorPlugin.Element>> elements,
            Supplier<DecorPlugin.Config> configSupplier
    ) {
        this.plugin = plugin;
        this.sky = sky;
        this.elements = elements;
        this.configSupplier = configSupplier;
    }

    boolean markSpawned(UUID islandId) {
        synchronized (emptySweeps) {
            emptySweeps.removeInt(islandId);
            return spawnedIslands.add(islandId);
        }
    }

    void spawnForIsland(UUID islandId) {
        if (closed) return;
        var grp = elements.get(islandId);
        if (grp != null && !grp.isEmpty() && markSpawned(islandId)) grp.values().forEach(this::show);
    }

    void sweepIdle() {
        if (spawnedIslands.isEmpty()) return;
        Set<UUID> occupied = sky.occupiedIslands();
        List<LiveDecor> expired = new ArrayList<>();
        synchronized (emptySweeps) {
            for (UUID id : List.copyOf(spawnedIslands)) {
                if (occupied.contains(id)) {
                    emptySweeps.removeInt(id);
                    continue;
                }
                int count = emptySweeps.addTo(id, 1) + 1;
                if (count >= 2 && spawnedIslands.remove(id)) {
                    emptySweeps.removeInt(id);
                    var group = elements.get(id);
                    if (group != null) for (UUID key : group.keySet()) {
                        var old = scenes.remove(key);
                        if (old != null) expired.add(old);
                    }
                }
            }
        }
        expired.forEach(live -> live.handle().close());
    }

    void rerenderSpawned() {
        for (UUID islandId : List.copyOf(spawnedIslands)) {
            var grp = elements.get(islandId);
            if (grp != null) grp.values().forEach(this::show);
        }
    }

    void show(DecorPlugin.Element e) {
        if (sky.island(e.island()) == null || closed) return;
        if (e.action() == DecorPlugin.Action.TEXT || !configSupplier.get().allowExternalSkins()) {
            render(e, null);
        } else {
            plugin.get(SkinService.class).resolveNamedAsync(e.skin())
                    .whenComplete((skin, err) -> {
                        if (err != null) {
                            plugin.getSLF4JLogger().warn("Skin lookup failed for decor {} ({})", e.id(), e.skin(), err);
                        }
                        render(e, skin == null ? null : skin.orElse(null));
                    });
        }
    }

    private void render(DecorPlugin.Element e, @Nullable ResolvedSkin skin) {
        if (!isCurrent(e)) return;
        Location pos = resolveLocation(e);
        if (pos == null) return;
        DecorPlugin.Config cfg = configSupplier.get();
        var route = new VirtualInteraction.EntityRoute(
                plugin.scheduler(), EquipmentSlot.HAND, (p, event) -> plugin.onInteract(p, event, e, pos));
        List<SceneSpec> nodes = buildNodes(e, cfg.allowExternalSkins() ? skin : null, route);
        double y = e.action() == DecorPlugin.Action.TEXT ? pos.getY() + cfg.eyeOffset() : pos.getY();
        int viewRange = cfg.viewRange();
        LiveDecor existing = scenes.get(e.id());
        if (existing != null && existing.handle().isAlive()
                && existing.viewRange() == viewRange && sameAnchor(existing.handle(), pos, y)) {
            existing.handle().morphNodes(nodes);
            return;
        }
        SceneHandle handle = plugin.get(SceneEngine.class).spawn(
                pos.getWorld(), pos.getX(), y, pos.getZ(), pos.getYaw(), 0, nodes,
                SceneOptions.DEFAULT.withOwner(e.island()).withViewRadius(viewRange));
        installHandle(e, new LiveDecor(handle, viewRange));
    }

    private static boolean sameAnchor(SceneHandle handle, Location pos, double y) {
        return handle.world().getUID().equals(pos.getWorld().getUID())
                && Math.abs(handle.x() - pos.getX()) < 1e-4
                && Math.abs(handle.y() - y) < 1e-4
                && Math.abs(handle.z() - pos.getZ()) < 1e-4
                && Math.abs(handle.yaw() - pos.getYaw()) < 1e-4F;
    }

    private boolean isCurrent(DecorPlugin.Element e) {
        if (closed || !spawnedIslands.contains(e.island()) || sky.island(e.island()) == null) return false;
        var grp = elements.get(e.island());
        return grp != null && grp.get(e.id()) == e;
    }

    private @Nullable Location resolveLocation(DecorPlugin.Element e) {
        try {
            return e.spot().location(sky);
        } catch (SkyProblem missingWorld) {
            plugin.getSLF4JLogger().warn("Skipping decor {} on missing world {}", e.id(), e.spot().world());
            return null;
        }
    }

    private static List<SceneSpec> buildNodes(
            DecorPlugin.Element e, @Nullable ResolvedSkin skin, VirtualInteraction.EntityRoute route
    ) {
        if (e.action() == DecorPlugin.Action.TEXT) {
            return List.of(
                    SceneSpec.TextNode.simple(e.display()),
                    new SceneSpec.HitboxNode(new Vector3f(0, -0.25F, 0), 2, 0.5F, true, route)
            );
        }
        return List.of(new SceneSpec.MannequinNode(new Vector3f(), skin,
                MannequinStyle.DEFAULT.withCustomName(e.display(), true), Map.of(), route));
    }

    private void installHandle(DecorPlugin.Element e, LiveDecor live) {
        LiveDecor retire;
        synchronized (emptySweeps) {
            retire = isCurrent(e) ? scenes.put(e.id(), live) : live;
        }
        if (retire != null) retire.handle().close();
    }

    void hide(UUID id) {
        LiveDecor previous;
        synchronized (emptySweeps) {
            previous = scenes.remove(id);
        }
        if (previous != null) previous.handle().close();
    }

    private void hideIsland(UUID id) {
        List<LiveDecor> toClose = new ArrayList<>();
        synchronized (emptySweeps) {
            spawnedIslands.remove(id);
            emptySweeps.removeInt(id);
            var grp = elements.get(id);
            if (grp != null) collectScenesToClose(grp.keySet(), toClose);
        }
        toClose.forEach(live -> live.handle().close());
    }

    private void collectScenesToClose(Set<UUID> elementIds, List<LiveDecor> out) {
        for (UUID key : elementIds) {
            LiveDecor old = scenes.remove(key);
            if (old != null) out.add(old);
        }
    }

    void resetAll() {
        List<LiveDecor> toClose;
        synchronized (emptySweeps) {
            toClose = new ArrayList<>(scenes.values());
            scenes.clear();
            spawnedIslands.clear();
            emptySweeps.clear();
            elements.clear();
        }
        toClose.forEach(live -> live.handle().close());
    }

    void shutdown() {
        List<LiveDecor> toClose;
        synchronized (emptySweeps) {
            closed = true;
            toClose = new ArrayList<>(scenes.values());
            scenes.clear();
            spawnedIslands.clear();
            emptySweeps.clear();
        }
        toClose.forEach(live -> live.handle().close());
    }

    @EventHandler
    public void changed(SkyEvents.Changed event) {
        switch (event.kind()) {
            case DELETE -> hideIsland(event.island().id());
            case PURGE -> forgetIsland(event.island().id());
            default -> {}
        }
    }

    void forgetIsland(UUID id) {
        List<LiveDecor> toClose = new ArrayList<>();
        synchronized (emptySweeps) {
            var group = elements.remove(id);
            spawnedIslands.remove(id);
            emptySweeps.removeInt(id);
            if (group != null) collectScenesToClose(group.keySet(), toClose);
        }
        toClose.forEach(live -> live.handle().close());
    }
}
