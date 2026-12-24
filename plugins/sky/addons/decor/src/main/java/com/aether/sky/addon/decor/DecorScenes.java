package com.aether.sky.addon.decor;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.scene.ActorAppearance.MannequinStyle;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinService;
import com.aether.engine.spatial.PlayerSpatialListener;
import com.aether.engine.spatial.PlayerSpatialSnapshot;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.util.NumberConversions;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Manages lazy per-island hologram/NPC spawning, spatial tracking, and idle despawn sweeps. */
final class DecorScenes implements Listener, PlayerSpatialListener {
    private static final class LastCell {
        final UUID worldId;
        final long chunkKey;
        final @Nullable UUID islandId;

        LastCell(UUID worldId, long chunkKey, @Nullable UUID islandId) {
            this.worldId = worldId;
            this.chunkKey = chunkKey;
            this.islandId = islandId;
        }
    }

    private final DecorPlugin plugin;
    private final SkyService sky;
    private final Map<UUID, Map<UUID, DecorPlugin.Element>> elements;
    private final Supplier<DecorPlugin.Config> configSupplier;
    private final Map<UUID, SceneHandle> scenes = new ConcurrentHashMap<>();
    private final Set<UUID> spawnedIslands = ConcurrentHashMap.newKeySet();
    private final Map<UUID, LastCell> lastCells = new ConcurrentHashMap<>();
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

    void ensureIsland(Player p) {
        if (!sky.ready()) return;
        int bx = NumberConversions.floor(p.getX()), bz = NumberConversions.floor(p.getZ());
        UUID wid = p.getWorld().getUID();
        Island island = sky.at(wid, bx, bz);
        UUID islandId = island == null ? null : island.id();
        lastCells.put(p.getUniqueId(), new LastCell(wid, PackedPos.packChunkFromBlock(bx, bz), islandId));
        if (islandId != null) spawnForIsland(islandId);
    }

    void markSpawned(UUID islandId) {
        spawnedIslands.add(islandId);
        synchronized (emptySweeps) {
            emptySweeps.removeInt(islandId);
        }
    }

    void spawnForIsland(UUID islandId) {
        var grp = elements.get(islandId);
        if (grp == null || grp.isEmpty() || !spawnedIslands.add(islandId)) return;
        synchronized (emptySweeps) {
            emptySweeps.removeInt(islandId);
        }
        grp.values().forEach(this::show);
    }

    void sweepIdle() {
        if (spawnedIslands.isEmpty()) return;
        Set<UUID> occupied = new HashSet<>();
        for (LastCell cell : lastCells.values()) {
            if (cell.islandId != null) occupied.add(cell.islandId);
        }
        synchronized (emptySweeps) {
            for (UUID id : List.copyOf(spawnedIslands)) {
                if (occupied.contains(id)) {
                    emptySweeps.removeInt(id);
                    continue;
                }
                int count = emptySweeps.addTo(id, 1) + 1;
                if (count >= 2 && spawnedIslands.remove(id)) {
                    emptySweeps.removeInt(id);
                    hideIsland(id);
                }
            }
        }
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
                    .whenComplete((skin, err) -> render(e, skin == null ? null : skin.orElse(null)));
        }
    }

    private void render(DecorPlugin.Element e, @Nullable ResolvedSkin skin) {
        if (!isCurrent(e)) return;
        Location pos = resolveLocation(e);
        if (pos == null) return;
        DecorPlugin.Config cfg = configSupplier.get();
        var route = new VirtualInteraction.EntityRoute(
                plugin.scheduler(), EquipmentSlot.HAND, (p, event) -> plugin.onInteract(p, event, e, pos));
        List<SceneSpec> nodes = buildNodes(e, skin, route);
        double y = e.action() == DecorPlugin.Action.TEXT ? pos.getY() + cfg.eyeOffset() : pos.getY();
        SceneHandle handle = plugin.get(SceneEngine.class).spawnOwned(
                e.island(), pos.getWorld(), pos.getX(), y, pos.getZ(),
                pos.getYaw(), 0, nodes, cfg.viewRange(), null);
        installHandle(e, handle);
    }

    private boolean isCurrent(DecorPlugin.Element e) {
        if (closed || sky.island(e.island()) == null) return false;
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

    private void installHandle(DecorPlugin.Element e, SceneHandle handle) {
        SceneHandle prev = scenes.put(e.id(), handle);
        if (prev != null) prev.close();
        if (!isCurrent(e) && scenes.remove(e.id(), handle)) handle.close();
    }

    void hide(UUID id) {
        SceneHandle previous = scenes.remove(id);
        if (previous != null) previous.close();
    }

    private void hideIsland(UUID id) {
        var grp = elements.get(id);
        if (grp != null) grp.keySet().forEach(this::hide);
    }

    void shutdown() {
        closed = true;
        scenes.values().forEach(SceneHandle::close);
        scenes.clear();
        spawnedIslands.clear();
        lastCells.clear();
    }

    @EventHandler public void join(PlayerJoinEvent e) { ensureIsland(e.getPlayer()); }
    @EventHandler public void world(PlayerChangedWorldEvent e) { ensureIsland(e.getPlayer()); }
    @EventHandler public void quit(PlayerQuitEvent e) { lastCells.remove(e.getPlayer().getUniqueId()); }

    @Override
    public void onPositionChanged(PlayerSpatialSnapshot snapshot) {
        if (!sky.ready() || elements.isEmpty()) return;
        int bx = NumberConversions.floor(snapshot.x()), bz = NumberConversions.floor(snapshot.z());
        long chunkKey = PackedPos.packChunkFromBlock(bx, bz);
        UUID uid = snapshot.playerId(), wid = snapshot.worldId();
        LastCell prev = lastCells.get(uid);
        if (prev != null && prev.chunkKey == chunkKey && prev.worldId.equals(wid)) return;
        Island island = sky.at(wid, bx, bz);
        UUID islandId = island == null ? null : island.id();
        lastCells.put(uid, new LastCell(wid, chunkKey, islandId));
        if (islandId != null) spawnForIsland(islandId);
    }

    @EventHandler
    public void changed(SkyEvents.Changed event) {
        UUID id = event.island().id();
        var grp = elements.get(id);
        if (grp == null) return;
        switch (event.kind()) {
            case RESTORE -> spawnForIsland(id);
            case RESET, DELETE, PURGE -> {
                grp.keySet().forEach(this::hide);
                spawnedIslands.remove(id);
                if (event.kind() == SkyEvents.Changed.Kind.PURGE || event.kind() == SkyEvents.Changed.Kind.RESET) {
                    elements.remove(id);
                    if (event.kind() == SkyEvents.Changed.Kind.RESET) plugin.deleteIslandRows(id);
                }
            }
            default -> {}
        }
    }
}
