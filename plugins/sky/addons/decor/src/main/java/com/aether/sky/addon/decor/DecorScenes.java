package com.aether.sky.addon.decor;

import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.scene.ActorAppearance.MannequinStyle;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneOptions;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinService;
import com.aether.engine.text.CompiledRichText;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.kyori.adventure.text.Component;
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
    private record LiveDecor(SceneHandle handle, int viewRange, @Nullable HologramRefresh refresh) {
        void close() {
            if (refresh != null) refresh.close();
            handle.close();
        }
    }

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

    void placed(DecorPlugin.Element element) {
        var id = element.island();
        if (closed) return;
        if (spawnedIslands.contains(id)) show(element);
        else if (sky.occupiedIslands().contains(id)) spawnForIsland(id);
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
        expired.forEach(LiveDecor::close);
    }

    void rerenderSpawned() {
        for (UUID islandId : List.copyOf(spawnedIslands)) {
            var grp = elements.get(islandId);
            if (grp != null) grp.values().forEach(this::show);
        }
    }

    @Nullable Component sampled(UUID id) {
        var live = scenes.get(id);
        return live == null || live.refresh() == null ? null : live.refresh().label();
    }

    private void show(DecorPlugin.Element e) {
        var cfg = configSupplier.get();
        if (!isCurrent(e)) return;
        if (!cfg.allowedActions().contains(e.action())) {
            hideDisabled(e, cfg);
            return;
        }
        if (e.action() == DecorPlugin.Action.TEXT || !cfg.allowExternalSkins()) {
            render(e, cfg, null);
        } else {
            plugin.get(SkinService.class).resolveNamedAsync(e.skin())
                    .whenComplete((skin, err) -> {
                        if (err != null) {
                            plugin.getSLF4JLogger().warn("Skin lookup failed for decor {} ({})", e.id(), e.skin(), err);
                        }
                        render(e, cfg, skin == null ? null : skin.orElse(null));
                    });
        }
    }

    private void hideDisabled(DecorPlugin.Element e, DecorPlugin.Config cfg) {
        LiveDecor old;
        synchronized (emptySweeps) {
            if (cfg != configSupplier.get() || !isCurrent(e)) return;
            old = scenes.remove(e.id());
        }
        if (old != null) old.close();
    }

    private void render(DecorPlugin.Element e, DecorPlugin.Config cfg, @Nullable ResolvedSkin skin) {
        if (configSupplier.get() != cfg || !isCurrent(e)) return;
        Location pos = resolveLocation(e);
        if (pos == null) return;
        var route = new VirtualInteraction.EntityRoute(
                plugin.scheduler(), EquipmentSlot.HAND, (p, event) -> plugin.onInteract(p, event, e, pos));
        var dynamic = e.action() == DecorPlugin.Action.TEXT ? cfg.hologram().dynamic(e.label()) : null;
        var label = dynamic == null ? plugin.initial(e, cfg) : Component.empty();
        List<SceneSpec> nodes = buildNodes(e, skin, route, cfg, label);
        double y = e.action() == DecorPlugin.Action.TEXT ? pos.getY() + cfg.eyeOffset() : pos.getY();
        int viewRange = cfg.viewRange();
        if (dynamic == null && morphStatic(e, cfg, pos, y, nodes)) return;
        SceneHandle handle = plugin.get(SceneEngine.class).spawn(
                pos.getWorld(), pos.getX(), y, pos.getZ(), pos.getYaw(), 0, nodes,
                SceneOptions.DEFAULT.withOwner(e.island()).withViewRadius(viewRange));
        installHandle(e, cfg, handle, dynamic);
    }

    private boolean morphStatic(DecorPlugin.Element e, DecorPlugin.Config cfg, Location pos, double y, List<SceneSpec> nodes) {
        var existing = scenes.get(e.id());
        if (existing == null || existing.refresh() != null || !existing.handle().isAlive()
                || existing.viewRange() != cfg.viewRange() || !sameAnchor(existing.handle(), pos, y)) return false;
        if (configSupplier.get() == cfg && isCurrent(e)) existing.handle().morphNodes(nodes);
        return true;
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

    private List<SceneSpec> buildNodes(
            DecorPlugin.Element e, @Nullable ResolvedSkin skin, VirtualInteraction.EntityRoute route, DecorPlugin.Config cfg, Component label
    ) {
        if (e.action() == DecorPlugin.Action.TEXT) {
            return List.of(
                    cfg.hologram().node(label),
                    new SceneSpec.HitboxNode(new Vector3f(0, -0.25F, 0), 2, 0.5F, true, route)
            );
        }
        return List.of(new SceneSpec.MannequinNode(new Vector3f(), skin,
                MannequinStyle.DEFAULT.withCustomName(label, true), Map.of(), route));
    }

    private void installHandle(DecorPlugin.Element e, DecorPlugin.Config cfg, SceneHandle handle,
                               @Nullable CompiledRichText template) {
        HologramRefresh refresh = null;
        LiveDecor retired;
        try {
            if (template != null) refresh = new HologramRefresh(plugin, sky, handle, e.island(), cfg.hologram(), template);
            var live = new LiveDecor(handle, cfg.viewRange(), refresh);
            synchronized (emptySweeps) {
                retired = configSupplier.get() == cfg && isCurrent(e) ? scenes.put(e.id(), live) : live;
            }
        } catch (RuntimeException failure) {
            if (refresh != null) refresh.close();
            handle.close();
            throw failure;
        }
        if (retired != null) retired.close();
        if (refresh != null) refresh.prime();
    }

    void hide(UUID id) {
        LiveDecor previous;
        synchronized (emptySweeps) {
            previous = scenes.remove(id);
        }
        if (previous != null) previous.close();
    }

    private void hideIsland(UUID id) {
        List<LiveDecor> toClose = new ArrayList<>();
        synchronized (emptySweeps) {
            spawnedIslands.remove(id);
            emptySweeps.removeInt(id);
            var grp = elements.get(id);
            if (grp != null) collectScenesToClose(grp.keySet(), toClose);
        }
        toClose.forEach(LiveDecor::close);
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
        toClose.forEach(LiveDecor::close);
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
        toClose.forEach(LiveDecor::close);
    }

    @EventHandler
    public void changed(SkyEvents.Changed event) {
        switch (event.kind()) {
            case TRANSFER -> {
                UUID id = event.island().id();
                if (spawnedIslands.contains(id)) {
                    hideIsland(id);
                    spawnForIsland(id);
                }
            }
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
        toClose.forEach(LiveDecor::close);
    }
}
