package com.aether.sky.addon.decor;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.protocol.VirtualInteraction;
import com.aether.engine.scene.ActorAppearance.MannequinStyle;
import com.aether.engine.scene.SceneEngine;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.scene.SceneOptions;
import com.aether.engine.scene.SceneSpec;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.skin.ResolvedSkin;
import com.aether.engine.skin.SkinService;
import com.aether.engine.spatial.PlayerSpatialService;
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
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.util.NumberConversions;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Manages lazy per-island hologram/NPC spawning, spatial tracking, and idle despawn sweeps. */
final class DecorScenes implements Listener {
    private record LastCell(UUID worldId, long chunkKey, @Nullable UUID islandId) {}
    private record LiveDecor(SceneHandle handle, int viewRange) {}

    private final DecorPlugin plugin;
    private final SkyService sky;
    private final Map<UUID, Map<UUID, DecorPlugin.Element>> elements;
    private final Supplier<DecorPlugin.Config> configSupplier;
    private final SessionRegistry sessions;
    private final Map<UUID, LiveDecor> scenes = new ConcurrentHashMap<>();
    private final Set<UUID> spawnedIslands = ConcurrentHashMap.newKeySet();
    private final Object2IntOpenHashMap<UUID> emptySweeps = new Object2IntOpenHashMap<>();
    private SessionKey<LastCell> lastCellKey;
    private volatile boolean closed;

    DecorScenes(
            DecorPlugin plugin, SkyService sky,
            Map<UUID, Map<UUID, DecorPlugin.Element>> elements,
            Supplier<DecorPlugin.Config> configSupplier,
            SessionRegistry sessions
    ) {
        this.plugin = plugin;
        this.sky = sky;
        this.elements = elements;
        this.configSupplier = configSupplier;
        this.sessions = sessions;
    }

    void installSessions(ResourceScope scope) {
        this.lastCellKey = sessions.keys().register("aethersky_decor:last_cell", null, null, false, scope);
        sessions.addListener(new SessionListener() {
            @Override public void onJoin(AetherSession session, Player player) { observe(session, player.getWorld().getUID(), player.getX(), player.getZ()); }
            @Override public void onWorldSwitch(AetherSession session, Player player, @Nullable UUID prev, UUID next) {
                observe(session, player.getWorld().getUID(), player.getX(), player.getZ());
            }
        }, scope);
    }

    void attachOnline(PlayerSpatialService spatial) {
        var loops = plugin.get(ShardedEventLoopGroup.class);
        for (var session : sessions.onlineSnapshot()) {
            UUID id = session.playerId();
            loops.executeFor(id, () -> {
                if (closed || sessions.find(id) != session) return;
                var snapshot = spatial.snapshot(id);
                if (snapshot != null) onPositionChanged(snapshot);
            });
        }
    }

    boolean markSpawned(UUID islandId) {
        synchronized (emptySweeps) {
            emptySweeps.removeInt(islandId);
            return spawnedIslands.add(islandId);
        }
    }

    private void spawnForIsland(UUID islandId) {
        var grp = elements.get(islandId);
        if (grp != null && !grp.isEmpty() && markSpawned(islandId)) grp.values().forEach(this::show);
    }

    void sweepIdle() {
        if (spawnedIslands.isEmpty()) return;
        Set<UUID> occupied = new HashSet<>();
        for (AetherSession s : sessions.onlineSnapshot()) {
            LastCell cell = s.get(lastCellKey);
            if (cell != null && cell.islandId() != null) occupied.add(cell.islandId());
        }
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
        LiveDecor previous = scenes.remove(id);
        if (previous != null) previous.handle().close();
    }

    private void hideIsland(UUID id) {
        var grp = elements.get(id);
        if (grp != null) grp.keySet().forEach(this::hide);
    }

    void shutdown() {
        closed = true;
        scenes.values().forEach(live -> live.handle().close());
        scenes.clear();
        spawnedIslands.clear();
    }

    void onPositionChanged(PlayerSpatialSnapshot snapshot) {
        var session = sessions.find(snapshot.playerId());
        if (session != null) observe(session, snapshot.worldId(), snapshot.x(), snapshot.z());
    }

    private void observe(AetherSession session, UUID wid, double x, double z) {
        if (closed || !sky.ready()) return;
        int bx = NumberConversions.floor(x), bz = NumberConversions.floor(z);
        long chunkKey = PackedPos.packChunkFromBlock(bx, bz);
        LastCell prev = session.get(lastCellKey);
        if (prev != null && prev.chunkKey() == chunkKey && prev.worldId().equals(wid)) return;
        Island island = sky.at(wid, bx, bz);
        UUID islandId = island == null ? null : island.id();
        session.set(lastCellKey, new LastCell(wid, chunkKey, islandId));
        if (islandId != null) spawnForIsland(islandId);
    }

    @EventHandler
    public void changed(SkyEvents.Changed event) {
        UUID id = event.island().id();
        var grp = elements.get(id);
        if (grp == null) return;
        switch (event.kind()) {
            case RESTORE -> spawnForIsland(id);
            case PURGE -> forgetIsland(id);
            case DELETE -> {
                hideIsland(id);
                spawnedIslands.remove(id);
            }
            default -> {}
        }
    }

    void forgetIsland(UUID id) {
        var group = elements.remove(id);
        spawnedIslands.remove(id);
        if (group != null) group.keySet().forEach(this::hide);
    }
}
