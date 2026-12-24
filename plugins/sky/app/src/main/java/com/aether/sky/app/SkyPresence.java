package com.aether.sky.app;

import com.aether.sky.app.storage.IslandBinary;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.spatial.PlayerSpatialListener;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.spatial.PlayerSpatialSnapshot;
import com.aether.engine.world.BorderService;
import com.aether.gameplay.permission.PermissionService;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandFlightPolicy;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.WeatherType;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

final class SkyPresence implements Listener, PlayerSpatialListener {
    private final SkyRuntime sky;
    private final Map<String, IslandSpot> savedSpawn = new java.util.HashMap<>();
    private final BorderService borders;
    private final PermissionService permissions;
    private final Map<UUID, Player> online = new ConcurrentHashMap<>();
    private final Set<UUID> flight = ConcurrentHashMap.newKeySet();
    private final Set<UUID> climate = ConcurrentHashMap.newKeySet();
    private final KeyedCoalescer.SingleFlight<UUID> rescuing = new KeyedCoalescer.SingleFlight<>();

    SkyPresence(SkyRuntime sky) {
        this.sky = sky;
        borders = sky.plugin.get(BorderService.class);
        permissions = sky.plugin.get(PermissionService.class);
    }

    void install(ResourceScope scope) {
        sky.plugin.registerListener(this);
        scope.own(sky.plugin.get(PlayerSpatialService.class).addListener(this));
        scope.own(permissions.onUserChanged(this::refreshPlayer));
        scope.onClose(() -> {
            online.values().forEach(p -> sky.plugin.scheduler().runOnEntity(p, () -> leave(p), null));
            online.clear();
        });
    }

    List<Player> players() { return List.copyOf(online.values()); }

    @EventHandler
    public void join(PlayerJoinEvent e) {
        Player player = e.getPlayer();
        online.put(player.getUniqueId(), player);
        sky.players.joined(player);
        sky.plugin.scheduler().deferOnEntity(player, () -> arrived(player), null);
    }

    void arrived(Player player) {
        if (!sky.ready()) return;
        UUID id = player.getUniqueId();
        String pending = sky.players.current(player).evict();
        var current = sky.at(player.getLocation());
        if (!pending.isEmpty() && current != null && current.id().toString().equals(pending) && !current.equals(sky.member(id))) {
            evict(player, current.id()).thenCompose(v -> sky.players.store.mutateAsync(id, player.getName(), old -> old.arrived(pending)))
                    .whenComplete((data, error) -> {
                        if (error != null) sky.log(error);
                    });
            return;
        }
        if (!pending.isEmpty()) sky.players.store.mutateLoaded(id, old -> old.arrived(pending));
        update(player, true);
    }

    @EventHandler(priority = EventPriority.LOW)
    public void quit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        leave(player);
        online.remove(id);
        if (sky.ready()) sky.repo.directory.track(id, null);
    }

    @EventHandler
    public void world(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        sky.plugin.scheduler().deferOnEntity(player, () -> update(player, true), null);
    }

    @Override
    public void onPositionChanged(PlayerSpatialSnapshot snapshot) {
        if (!sky.ready()) return;
        UUID id = snapshot.playerId();
        UUID old = sky.repo.directory.position(id);
        if (!sky.managed(snapshot.worldId())) {
            if (old != null) refreshPlayer(id);
            return;
        }
        Island current = sky.at(snapshot.worldId(), (int) Math.floor(snapshot.x()), (int) Math.floor(snapshot.z()));
        if (current == null || !current.id().equals(old) || sky.belowVoid(snapshot.worldId(), snapshot.y())) refreshPlayer(id);
    }

    private void refreshPlayer(UUID id) {
        Player player = online.get(id);
        if (player != null) sky.plugin.scheduler().runOnEntity(player, () -> update(player, true), null);
    }

    void refresh(UUID island) {
        if (sky.ready()) sky.repo.directory.onlinePlayersOnIsland(island).forEach(this::refreshPlayer);
    }

    void update(Player player, boolean force) {
        if (!sky.ready()) return;
        UUID id = player.getUniqueId();
        Location pos = player.getLocation();
        UUID old = sky.repo.directory.position(id);
        if (!sky.managed(pos.getWorld().getUID())) {
            sky.repo.directory.track(id, null);
            leave(player);
            return;
        }
        Island at = sky.at(pos);
        if (pos.getY() < pos.getWorld().getMinHeight() - 2 || at == null) {
            rescue(player, old);
            return;
        }
        if (sky.lifecycle.frozen.contains(at.id())) {
            if (!at.id().equals(old)) evict(player, at.id()).exceptionally(sky::log);
            return;
        }
        var data = sky.repo.cached(at.id());
        if (data == null) {
            sky.repo.load(at.id()).thenAccept(d -> refreshPlayer(id)).exceptionally(sky::log);
            return;
        }
        enter(player, data, old, force);
    }

    private void enter(Player player, IslandData data, @Nullable UUID old, boolean force) {
        UUID id = player.getUniqueId();
        Island at = data.view();
        if (!sky.enter(data, id) && !player.hasPermission("aethersky.bypass")) {
            evict(player, at.id()).exceptionally(sky::log);
            return;
        }
        if (!force && at.id().equals(old)) return;
        sky.repo.directory.track(id, at.id());
        apply(player, data);
        if (!at.id().equals(old)) player.showTitle(Title.title(Component.text(at.name()), Component.text(data.meta.getOrDefault("welcome", ""))));
    }

    private void apply(Player player, IslandData d) {
        var prefs = sky.players.current(player).prefs();
        var a = d.area;
        if (prefs.border().equals("off")) borders.clear(player);
        else borders.show(player, a.minX() + a.diameter() / 2.0, a.minZ() + a.diameter() / 2.0, a.diameter(),
                BorderService.Color.valueOf(prefs.border().toUpperCase(java.util.Locale.ROOT)), 2, 5);
        if (prefs.flight() && canFly(player, d)) {
            if (!player.getAllowFlight()) {
                flight.add(player.getUniqueId());
                player.setAllowFlight(true);
                player.setFlying(true);
            }
        } else stopFlight(player);
        if (sky.config.weather()) climate(player, d);
    }

    private void climate(Player player, IslandData data) {
        climate.add(player.getUniqueId());
        switch (data.meta.getOrDefault("time", "auto")) {
            case "day" -> player.setPlayerTime(6000, false);
            case "night" -> player.setPlayerTime(18000, false);
            default -> player.resetPlayerTime();
        }
        switch (data.meta.getOrDefault("weather", "auto")) {
            case "clear" -> player.setPlayerWeather(WeatherType.CLEAR);
            case "rain" -> player.setPlayerWeather(WeatherType.DOWNFALL);
            default -> player.resetPlayerWeather();
        }
    }

    boolean canFly(Player player, IslandData data) {
        if (!sky.flags.allowed(data, player.getUniqueId(), "fly")) return false;
        var policy = AetherServiceHub.find(IslandFlightPolicy.class);
        boolean permitted = permissions.hasPermission(player, "aethersky.fly");
        return policy == null ? permitted : policy.allowed(data.view(), player, permitted);
    }

    private void leave(Player player) {
        stopFlight(player);
        borders.clear(player);
        if (climate.remove(player.getUniqueId())) {
            player.resetPlayerTime();
            player.resetPlayerWeather();
        }
    }

    private void stopFlight(Player player) {
        if (!flight.remove(player.getUniqueId())) return;
        if (player.getGameMode() == GameMode.CREATIVE || player.getGameMode() == GameMode.SPECTATOR) return;
        player.setFlying(false);
        player.setAllowFlight(false);
        player.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, 80, 0, true, false));
        sky.teleports.protectFall(player);
        player.sendActionBar(Component.text(sky.text(player, "flight")));
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void voidDamage(EntityDamageEvent event) {
        if (event.getCause() != EntityDamageEvent.DamageCause.VOID || !(event.getEntity() instanceof Player p)) return;
        if (!sky.managed(p.getWorld().getUID())) return;
        event.setCancelled(true);
        if (sky.ready()) rescue(p, sky.repo.directory.position(p.getUniqueId()));
    }

    private void rescue(Player player, @Nullable UUID previous) {
        UUID id = player.getUniqueId();
        if (rescuing.busy(id)) return;
        rescuing.run(id, () -> {
            Island island = previous == null ? sky.member(id) : sky.island(previous);
            if (island == null || sky.lifecycle.frozen.contains(island.id())) return spawn(player);
            return sky.repo.load(island.id()).thenCompose(data -> sky.lifecycle.home(player, data, "", false))
                    .exceptionally(ex -> false).thenCompose(ok -> ok ? CompletableFuture.completedFuture(true) : spawn(player));
        }).thenCompose(ok -> {
            if (!ok || sky.config.costs().rescueMinor() == 0) return CompletableFuture.<Void>completedFuture(null);
            return sky.spend(id, null, sky.config.costs().rescueMinor(), "rescue", () -> CompletableFuture.completedFuture(null));
        }).exceptionally(ex -> sky.commands.failure(player, ex));
    }

    void readSpawn(com.aether.core.db.SqlSession s) {
        var row = s.queryOne("SELECT meta_value FROM " + sky.tables.system + " WHERE meta_key='server_spawn'",
                com.aether.core.db.SqlSession.ParamBinder.NONE, r -> r.getString(1));
        if (row != null) IslandBinary.homes(java.util.Base64.getDecoder().decode(row), savedSpawn);
    }

    void applySpawn() {
        var home = savedSpawn.get("server_spawn");
        if (home == null) return;
        var world = org.bukkit.Bukkit.getWorlds().stream().filter(home::matches).findFirst().orElse(null);
        if (world != null && !sky.managed(world.getUID())) sky.spawn = home.location(world);
    }

    void setSpawn(Player player) {
        var pos = player.getLocation();
        if (sky.managed(pos.getWorld().getUID())) throw new SkyProblem("spawn-outside");
        var options = new SafeTeleportService.Options(0, 0, false);
        sky.teleports.find(pos, options, loc -> loc.getBlockY() == pos.getBlockY()).thenCompose(safe -> {
            if (safe == null) throw new SkyProblem("spawn-outside");
            byte[] bytes = IslandBinary.homes(Map.of("server_spawn", IslandSpot.at(safe)));
            return sky.storage().writeVoidAsync(s -> {
                s.update("DELETE FROM " + sky.tables.system + " WHERE meta_key='server_spawn'", com.aether.core.db.SqlSession.ParamBinder.NONE);
                s.update("INSERT INTO " + sky.tables.system + "(meta_key,meta_value) VALUES('server_spawn',?)",
                        q -> q.setString(1, java.util.Base64.getEncoder().encodeToString(bytes)));
            }).thenRun(() -> sky.spawn = safe);
        }).thenRun(() -> player.sendMessage(sky.text(player, "admin-spawn"))).exceptionally(ex -> sky.commands.failure(player, ex));
    }

    CompletableFuture<Boolean> spawn(Player player) {
        return sky.teleports.teleport(player, sky.spawn, SafeTeleportService.Options.IMMEDIATE);
    }

    CompletableFuture<Void> evict(Player player, UUID island) {
        return sky.plugin.scheduler().supplyOnEntity(player, () -> {
            var current = sky.at(player.getLocation());
            return current == null || !current.id().equals(island) ? CompletableFuture.completedFuture(true) : spawn(player);
        }).thenCompose(task -> task).thenAccept(done -> {
            if (!done) throw new SkyProblem("errors.evict");
        });
    }

    CompletableFuture<Void> evictAll(UUID island) {
        var futures = new java.util.ArrayList<CompletableFuture<Void>>();
        for (UUID id : sky.repo.directory.onlinePlayersOnIsland(island)) {
            var player = online.get(id);
            if (player != null) futures.add(evict(player, island));
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    @EventHandler(ignoreCancelled = true)
    public void portal(PlayerPortalEvent e) {
        if (!sky.managed(e.getFrom().getWorld().getUID())) return;
        e.setCancelled(true);
        Island island = sky.at(e.getFrom());
        if (island == null) return;
        var destination = sky.dimension(e.getFrom().getWorld()).environment() == World.Environment.NORMAL
                ? (e.getCause() == PlayerTeleportEvent.TeleportCause.NETHER_PORTAL ? World.Environment.NETHER : World.Environment.THE_END)
                : World.Environment.NORMAL;
        sky.lifecycle.dimension(e.getPlayer(), island, destination).whenComplete((ok, failure) -> {
            if (failure != null) sky.commands.failure(e.getPlayer(), failure);
            else if (Boolean.TRUE.equals(ok)) e.getPlayer().sendMessage(sky.commands.link(e.getPlayer(), sky.text(e.getPlayer(), "back"), "go", ""));
        });
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent e) {
        if (!sky.managed(e.getTo().getWorld().getUID())) return;
        var island = sky.at(e.getTo());
        var data = island == null ? null : sky.repo.cached(island.id());
        if (data == null || sky.lifecycle.frozen.contains(island.id()) ||
                (!sky.enter(data, e.getPlayer().getUniqueId()) && !e.getPlayer().hasPermission("aethersky.bypass"))) {
            e.setCancelled(true);
            return;
        }
        sky.plugin.scheduler().deferOnEntity(e.getPlayer(), () -> update(e.getPlayer(), true), null);
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        Player p = event.getPlayer();
        if (!sky.ready() || !sky.managed(p.getWorld().getUID())) return;
        event.setRespawnLocation(sky.spawn);
        var island = sky.member(p.getUniqueId());
        if (island != null) sky.plugin.scheduler().deferOnEntity(p, () -> sky.repo.load(island.id())
                .thenCompose(data -> sky.lifecycle.home(p, data, "", false))
                .whenComplete((value, ex) -> {
                    if (ex != null) sky.commands.failure(p, ex);
                }), null);
    }
}
