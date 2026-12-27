package com.aether.sky.app;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.spatial.PlayerSpatialSnapshot;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.world.BorderService;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.util.NumberConversions;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

final class SkyPresence implements Listener {
    private final SkyRuntime sky;
    private final SessionRegistry sessions;
    private final BorderService borders;
    private final PermissionService permissions;
    private final CooldownStore cooldowns;
    private final HudArbitrator hud;
    private SessionKey<SkyPresenceState> stateKey;
    private final KeyedCoalescer.SingleFlight<UUID> rescuing = new KeyedCoalescer.SingleFlight<>();
    private final KeyedCoalescer.SingleFlight<UUID> portaling = new KeyedCoalescer.SingleFlight<>();

    SkyPresence(SkyRuntime sky) {
        this.sky = sky;
        this.sessions = sky.plugin.get(SessionRegistry.class);
        borders = sky.plugin.get(BorderService.class);
        permissions = sky.plugin.get(PermissionService.class);
        cooldowns = sky.plugin.get(CooldownStore.class);
        hud = sky.plugin.get(HudArbitrator.class);
    }

    void install(ResourceScope scope) {
        stateKey = sessions.keys().register("aethersky:presence", ignored -> new SkyPresenceState(), this::detachState, false, scope);
        sessions.addListener(new SessionListener() {
            @Override
            public void onJoin(AetherSession session, Player player) {
                var st = session.getOrCreate(stateKey);
                st.player = player;
                if (sky.ready()) join(player);
            }

            @Override
            public void onWorldSwitch(AetherSession session, Player player, @Nullable UUID previousWorldId, UUID newWorldId) {
                SkyPresenceState st = session.get(stateKey);
                if (st != null) st.borderIsland = null;
                scheduleRefresh(session.playerId(), true);
            }

            @Override
            public void onQuit(AetherSession session) {
                if (sky.ready() && sessions.find(session.playerId()) == null) sky.repo.directory.track(session.playerId(), null);
            }
        }, scope);
        sky.plugin.registerListener(this);
        scope.own(sky.plugin.get(PlayerSpatialService.class).onPositionChanged(this::onPositionChanged));
        scope.own(permissions.onUserChanged(this::refreshPlayer));
    }

    private void detachState(SkyPresenceState st) {
        Player player = st.player;
        st.player = null;
        st.loadingPos.set(false);
        if (player == null) return;
        if (org.bukkit.Bukkit.isOwnedByCurrentRegion(player)) {
            st.leave(sky, borders, hud, player);
        } else {
            sky.plugin.scheduler().runOnEntity(player, () -> st.leave(sky, borders, hud, player), null);
        }
    }

    Collection<Player> players() {
        List<Player> out = new ArrayList<>();
        for (AetherSession s : sessions.onlineSnapshot()) {
            Player p = s.bukkitPlayer();
            if (p != null) out.add(p);
        }
        return Collections.unmodifiableList(out);
    }

    void join(Player player) {
        var players = sky.storage().players();
        var session = sessions.find(player.getUniqueId());
        if (session == null || session.bukkitPlayer() != player) return;
        players.store.attachAsync(session.playerId(), player.getName()).thenAccept(loaded ->
                sky.plugin.scheduler().deferOnEntity(player, () -> {
                    if (!sky.ready() || sessions.find(session.playerId()) != session || sky.storage().players() != players) return;
                    players.finishJoin(player);
                    arrived(player);
                }, null)).exceptionally(sky::log);
    }

    boolean current(Player player) {
        var session = sessions.find(player.getUniqueId());
        return session != null && session.bukkitPlayer() == player;
    }

    boolean bypass(Player player) {
        return current(player) && permissions.hasPermission(player, "aethersky.bypass");
    }

    private void arrived(Player player) {
        if (!sky.ready()) return;
        UUID id = player.getUniqueId();
        String pending = sky.storage().players().current(player).evict();
        Island current = sky.at(player.getLocation());
        if (!pending.isEmpty() && current != null && current.id().toString().equals(pending) && !current.sameIsland(sky.member(id))) {
            evict(player, current.id(), false)
                    .thenCompose(v -> sky.storage().players().store.mutateAsync(id, player.getName(), old -> old.arrived(pending)))
                    .whenComplete((data, error) -> {
                        if (error != null) sky.log(error);
                    });
            return;
        }
        if (!pending.isEmpty()) sky.storage().players().store.mutateLoaded(id, old -> old.arrived(pending));
        update(player);
    }

    void onPositionChanged(PlayerSpatialSnapshot snapshot) {
        if (!sky.ready()) return;
        UUID id = snapshot.playerId();
        if (rescuing.busy(id)) return;
        UUID old = sky.repo.directory.position(id);
        if (!sky.managed(snapshot.worldId())) {
            if (old != null) refreshPlayer(id);
            return;
        }
        Island current = sky.at(snapshot.worldId(), NumberConversions.floor(snapshot.x()), NumberConversions.floor(snapshot.z()));
        boolean outOrVoid = (current == null && old != null) || sky.belowVoid(snapshot.worldId(), snapshot.y());
        if (outOrVoid || (current != null && !current.id().equals(old))) refreshPlayer(id);
    }

    void refreshPlayer(UUID id) { scheduleRefresh(id, false); }

    private void scheduleRefresh(UUID id, boolean nextTick) {
        if (!sky.ready() || sky.storage().players().store.getOnline(id) == null) return;
        var session = sessions.find(id);
        if (session == null) return;
        var player = session.bukkitPlayer();
        if (player == null) return;
        var state = session.getOrCreate(stateKey);
        var scheduler = sky.plugin.scheduler();
        state.refresh.submit((dispatch, retired) -> {
            if (nextTick) scheduler.deferOnEntity(player, dispatch, retired);
            else scheduler.runOnEntity(player, dispatch, retired);
        }, () -> {
            if (sessions.find(id) == session) update(player);
        });
    }

    void refresh(UUID island) {
        if (sky.ready()) sky.repo.directory.onlinePlayersOnIsland(island).forEach(this::refreshPlayer);
    }

    void refreshAll() {
        for (var session : sessions.onlineSnapshot()) refreshPlayer(session.playerId());
    }

    void update(Player player) {
        if (!sky.ready()) return;
        UUID id = player.getUniqueId();
        World world = player.getWorld();
        UUID old = sky.repo.directory.position(id);
        if (!sky.skyWorlds.managed(world)) {
            sky.repo.directory.track(id, null);
            leave(player);
            return;
        }
        var entry = sky.repo.directory.atEntry(NumberConversions.floor(player.getX()), NumberConversions.floor(player.getZ()));
        if (sky.belowVoid(world.getUID(), player.getY()) || entry == null) {
            if (!player.hasPermission("aethersky.bypass")) rescue(player, old);
            return;
        }
        if (entry.frozen) {
            if (!entry.id.equals(old)) evict(player, entry.id, false).exceptionally(sky::log);
            return;
        }
        IslandData data = (IslandData) entry.hot;
        if (data == null) {
            loadPosition(player, entry.id);
            return;
        }
        enter(player, data, old);
    }

    private void loadPosition(Player player, UUID island) {
        SkyPresenceState st = state(player);
        if (st == null || !st.loadingPos.compareAndSet(false, true)) return;
        sky.repo.load(island).whenComplete((d, error) -> {
            st.loadingPos.set(false);
            if (error != null) sky.log(error);
            else if (current(player)) refreshPlayer(player.getUniqueId());
        });
    }

    private void enter(Player player, IslandData data, @Nullable UUID old) {
        UUID id = player.getUniqueId();
        Island at = data.view();
        String worldKey = sky.skyWorlds.canonicalKey(player.getWorld());
        if (worldKey == null) return;
        if (!sky.enter(data, worldKey, id) && !player.hasPermission("aethersky.bypass")) {
            evict(player, at.id(), false).exceptionally(sky::log);
            return;
        }
        sky.repo.directory.track(id, at.id());
        apply(player, data);
        if (!at.id().equals(old) && sky.config.welcome()) {
            player.showTitle(Title.title(Component.text(at.name()), Component.text(data.meta.getOrDefault("welcome", ""))));
        }
    }

    private @Nullable SkyPresenceState state(Player player) {
        AetherSession s = sessions.find(player.getUniqueId());
        if (s == null || s.bukkitPlayer() != player) return null;
        SkyPresenceState st = s.getOrCreate(stateKey);
        st.player = player;
        return st;
    }

    private void apply(Player player, IslandData d) {
        SkyPresenceState st = state(player);
        if (st != null) st.apply(sky, borders, hud, player, d, canFly(player, d));
    }

    boolean canFly(Player player, IslandData data) {
        String worldKey = sky.skyWorlds.canonicalKey(player.getWorld());
        if (worldKey == null || !sky.flags.allowed(data, worldKey, player.getUniqueId(), "fly")) return false;
        boolean permitted = permissions.hasPermission(player, "aethersky.fly");
        return permitted && sky.cap(data.view(), "island_fly", 1) > 0;
    }

    private void leave(Player player) {
        AetherSession s = sessions.find(player.getUniqueId());
        SkyPresenceState st = s == null ? null : s.get(stateKey);
        if (st != null) st.leave(sky, borders, hud, player);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void voidDamage(EntityDamageEvent event) {
        if (event.getCause() != EntityDamageEvent.DamageCause.VOID || !(event.getEntity() instanceof Player p)) return;
        if (!sky.skyWorlds.managed(p.getWorld()) || p.hasPermission("aethersky.bypass")) return;
        event.setCancelled(true);
        if (sky.ready()) rescue(p, sky.repo.directory.position(p.getUniqueId()));
        else sky.skyWorlds.spawn(p);
    }

    private void rescue(Player player, @Nullable UUID previous) {
        UUID id = player.getUniqueId();
        if (rescuing.busy(id)) return;
        rescuing.run(id, () -> {
            Island island = previous == null ? sky.member(id) : sky.island(previous);
            if (island == null || sky.lifecycle.frozen.contains(island.id())) return sky.skyWorlds.spawn(player);
            return sky.spend(id, null, sky.config.costs().rescueMinor(), "rescue", () ->
                    sky.repo.load(island.id()).thenCompose(data -> sky.lifecycle.home(player, data, "", false))
                            .thenApply(SkyPresence::requireReturned))
                    .exceptionallyCompose(error -> {
                        var safety = sky.skyWorlds.spawn(player);
                        sky.commands.failure(player, error);
                        return safety;
                    });
        }).whenComplete((ok, error) -> {
            if (error != null) sky.commands.failure(player, error);
        });
    }

    private static boolean requireReturned(boolean ok) {
        if (!ok) throw new SkyProblem("errors.return");
        return true;
    }

    CompletableFuture<Void> evict(Player player, UUID island, boolean visitorCommand) {
        return runEvict(player, !visitorCommand, () -> {
            if (visitorCommand && bypass(player)) throw new SkyProblem("errors.hierarchy");
            Island current = sky.at(player.getLocation());
            return current == null || !current.id().equals(island) ? CompletableFuture.completedFuture(true) : sky.skyWorlds.spawn(player);
        });
    }

    private CompletableFuture<Void> runEvict(Player player, boolean ignoreOffline, Supplier<CompletableFuture<Boolean>> check) {
        UUID uid = player.getUniqueId();
        return sky.plugin.scheduler().supplyOnEntity(player, check).thenCompose(task -> task).thenAccept(done -> {
            if (!done) throw new SkyProblem("errors.evict");
        }).exceptionallyCompose(ex -> ignoreOffline && sessions.find(uid) == null
                ? CompletableFuture.completedFuture(null) : CompletableFuture.failedFuture(ex));
    }

    CompletableFuture<Void> evictAll(UUID island) {
        var futures = new ArrayList<CompletableFuture<Void>>();
        for (UUID id : sky.repo.directory.onlinePlayersOnIsland(island)) {
            AetherSession s = sessions.find(id);
            Player player = s == null ? null : s.bukkitPlayer();
            if (player != null) futures.add(evict(player, island, false));
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    CompletableFuture<Void> evictInArea(Island.Area area) {
        var spatial = sky.plugin.get(PlayerSpatialService.class);
        var futures = new ArrayList<CompletableFuture<Void>>();
        for (AetherSession s : sessions.onlineSnapshot()) {
            Player player = s.bukkitPlayer();
            if (player == null) continue;
            var snap = spatial.snapshot(s.playerId());
            if (snap != null && (!sky.managed(snap.worldId()) || !area.contains(NumberConversions.floor(snap.x()), NumberConversions.floor(snap.z())))) continue;
            futures.add(runEvict(player, true, () -> {
                Location pos = player.getLocation();
                return !sky.skyWorlds.managed(pos.getWorld()) || !area.contains(pos.getBlockX(), pos.getBlockZ())
                        ? CompletableFuture.completedFuture(true) : sky.skyWorlds.spawn(player);
            }));
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    @EventHandler(ignoreCancelled = true)
    public void portal(PlayerPortalEvent e) {
        if (!sky.ready()) return;
        World fromWorld = e.getFrom().getWorld();
        if (fromWorld == null || !sky.skyWorlds.managed(fromWorld)) return;
        e.setCancelled(true);
        Player player = e.getPlayer();
        if (!cooldowns.tryAcquire(player.getUniqueId(), "sky.portal", Duration.ofSeconds(2))) return;
        if (portaling.busy(player.getUniqueId())) return;
        Island island = sky.repo.directory.at(e.getFrom().getBlockX(), e.getFrom().getBlockZ());
        var dim = sky.skyWorlds.dimension(fromWorld);
        if (island == null || dim == null) return;
        World.Environment destination = dim.environment() == World.Environment.NORMAL
                ? (e.getCause() == PlayerTeleportEvent.TeleportCause.NETHER_PORTAL ? World.Environment.NETHER : World.Environment.THE_END)
                : World.Environment.NORMAL;
        portaling.run(player.getUniqueId(), () -> sky.lifecycle.dimension(player, island, destination))
                .whenComplete((ok, failure) -> {
                    if (failure != null) sky.commands.failure(player, failure);
                    else if (Boolean.TRUE.equals(ok)) player.sendMessage(sky.commands.link(player, sky.message("back"), "go", ""));
                });
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent e) {
        if (!sky.ready()) return;
        World toWorld = e.getTo().getWorld();
        String worldKey = sky.skyWorlds.canonicalKey(toWorld);
        if (worldKey == null) return;
        var entry = sky.repo.directory.atEntry(e.getTo().getBlockX(), e.getTo().getBlockZ());
        if (entry == null) {
            if (!e.getPlayer().hasPermission("aethersky.bypass")) e.setCancelled(true);
            return;
        }
        if (entry.frozen) {
            e.setCancelled(true);
            return;
        }
        IslandData data = (IslandData) entry.hot;
        if (data == null) {
            e.setCancelled(true);
            Location target = e.getTo().clone();
            sky.repo.load(entry.id)
                    .thenCompose(loaded -> sky.travel(e.getPlayer(), loaded, target, false, () -> true))
                    .exceptionally(ex -> {
                        sky.commands.failure(e.getPlayer(), ex);
                        return false;
                    });
            return;
        }
        if (!sky.enter(data, worldKey, e.getPlayer().getUniqueId()) && !e.getPlayer().hasPermission("aethersky.bypass")) {
            e.setCancelled(true);
            e.getPlayer().sendMessage(sky.message("errors.locked"));
            return;
        }
        scheduleRefresh(e.getPlayer().getUniqueId(), true);
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        Player p = event.getPlayer();
        if (!sky.ready() || !sky.managed(p.getWorld().getUID())) return;
        if (event.isBedSpawn() || event.isAnchorSpawn()) {
            Location bed = event.getRespawnLocation();
            Island bedIsland = sky.at(bed);
            if (bedIsland != null && !sky.lifecycle.frozen.contains(bedIsland.id())
                    && canRespawnAt(p, bedIsland, bed.getWorld())) {
                return;
            }
        }
        Island island = sky.member(p.getUniqueId());
        IslandData data = island == null ? null : sky.repo.cached(island.id());
        if (data != null && !sky.lifecycle.frozen.contains(data.id)) {
            String primary = data.meta.getOrDefault("primary", "main");
            IslandSpot spot = data.homes.get(primary);
            if (spot != null) {
                event.setRespawnLocation(spot.location(sky));
                return;
            }
        }
        event.setRespawnLocation(sky.spawn);
    }

    private boolean canRespawnAt(Player player, Island island, @Nullable World world) {
        if (player.hasPermission("aethersky.bypass")) return true;
        String worldKey = sky.skyWorlds.canonicalKey(world);
        if (worldKey == null || sky.banned(island.id(), player.getUniqueId())) return false;
        IslandData data = sky.repo.cached(island.id());
        if (data != null) return sky.enter(data, worldKey, player.getUniqueId());
        return island.sameIsland(sky.member(player.getUniqueId())) || !sky.locked(island.id(), worldKey);
    }
}
