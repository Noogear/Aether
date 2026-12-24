package com.aether.sky.app;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.spatial.PlayerSpatialListener;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.spatial.PlayerSpatialSnapshot;
import com.aether.engine.spatial.SpatialProbe;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.world.BorderService;
import com.aether.gameplay.common.CooldownStore;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyProblem;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.WeatherType;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.util.NumberConversions;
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

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

final class SkyPresence implements Listener, PlayerSpatialListener {
    private static final class PresenceState {
        @Nullable UUID borderIsland;
        int borderSize;
        @Nullable String borderColor;
        boolean flight;
        boolean climate;
        @Nullable String timeMode;
        @Nullable String weatherMode;
    }

    private static final Key FLIGHT_HUD = Key.key("aethersky", "flight");
    private final SkyRuntime sky;
    private final BorderService borders;
    private final PermissionService permissions;
    private final CooldownStore cooldowns;
    private final HudArbitrator hud;
    private final Map<UUID, Player> online = new ConcurrentHashMap<>();
    private final Map<UUID, PresenceState> states = new ConcurrentHashMap<>();
    private final Set<UUID> loadingPos = ConcurrentHashMap.newKeySet();
    private final KeyedCoalescer.SingleFlight<UUID> rescuing = new KeyedCoalescer.SingleFlight<>();
    private final KeyedCoalescer.SingleFlight<UUID> portaling = new KeyedCoalescer.SingleFlight<>();

    SkyPresence(SkyRuntime sky) {
        this.sky = sky;
        borders = sky.plugin.get(BorderService.class);
        permissions = sky.plugin.get(PermissionService.class);
        cooldowns = sky.plugin.get(CooldownStore.class);
        hud = sky.plugin.get(HudArbitrator.class);
    }

    void install(ResourceScope scope) {
        sky.plugin.registerListener(this);
        scope.own(sky.plugin.get(PlayerSpatialService.class).addListener(this));
        scope.own(permissions.onUserChanged(this::refreshPlayer));
        scope.onClose(() -> {
            online.values().forEach(p -> sky.plugin.scheduler().runOnEntity(p, () -> leave(p), null));
            online.clear();
            states.clear();
        });
    }

    Collection<Player> players() { return Collections.unmodifiableCollection(online.values()); }

    @EventHandler
    public void join(PlayerJoinEvent e) {
        Player player = e.getPlayer();
        online.put(player.getUniqueId(), player);
        if (sky.players != null) sky.players.joined(player);
        sky.plugin.scheduler().deferOnEntity(player, () -> arrived(player), null);
    }

    void arrived(Player player) {
        if (!sky.ready()) return;
        UUID id = player.getUniqueId();
        String pending = sky.players.current(player).evict();
        Island current = sky.at(player.getLocation());
        if (!pending.isEmpty() && current != null && current.id().toString().equals(pending) && !current.sameIsland(sky.member(id))) {
            evict(player, current.id())
                    .thenCompose(v -> sky.players.store.mutateAsync(id, player.getName(), old -> old.arrived(pending)))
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
        states.remove(id);
        loadingPos.remove(id);
        if (sky.ready()) sky.repo.directory.track(id, null);
    }

    @EventHandler
    public void world(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        PresenceState st = states.get(player.getUniqueId());
        if (st != null) st.borderIsland = null;
        sky.plugin.scheduler().deferOnEntity(player, () -> update(player, true), null);
    }

    @Override
    public void onPositionChanged(PlayerSpatialSnapshot snapshot) {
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
            if (!entry.id.equals(old)) evict(player, entry.id).exceptionally(sky::log);
            return;
        }
        IslandData data = (IslandData) entry.hot;
        if (data == null) {
            if (loadingPos.add(id)) {
                sky.repo.load(entry.id).whenComplete((d, ex) -> {
                    loadingPos.remove(id);
                    if (ex == null) refreshPlayer(id);
                });
            }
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
        if (!at.id().equals(old) && sky.config.welcome()) {
            player.showTitle(Title.title(Component.text(at.name()), Component.text(data.meta.getOrDefault("welcome", ""))));
        }
    }

    private PresenceState state(UUID id) {
        return states.computeIfAbsent(id, ignored -> new PresenceState());
    }

    private void apply(Player player, IslandData d) {
        var prefs = sky.players.current(player).prefs();
        PresenceState st = state(player.getUniqueId());
        var a = d.area;
        String border = prefs.border();
        if ("off".equals(border)) {
            if (st.borderIsland != null) {
                st.borderIsland = null;
                borders.clear(player);
            }
        } else if (!d.id.equals(st.borderIsland) || st.borderSize != a.sizeChunks() || !border.equals(st.borderColor)) {
            st.borderIsland = d.id;
            st.borderSize = a.sizeChunks();
            st.borderColor = border;
            borders.show(player, a.centerX(), a.centerZ(), a.diameter(),
                    BorderService.Color.valueOf(border.toUpperCase(Locale.ROOT)), 2, 5);
        }
        if (prefs.flight() && canFly(player, d)) {
            if (!player.getAllowFlight()) {
                st.flight = true;
                player.setAllowFlight(true);
                if (isAirborne(player)) player.setFlying(true);
            }
        } else stopFlight(player);
        if (sky.config.weather()) climate(player, st, d);
    }

    private void climate(Player player, PresenceState st, IslandData data) {
        st.climate = true;
        String timeMode = data.meta.getOrDefault("time", "auto");
        if (!timeMode.equals(st.timeMode)) {
            st.timeMode = timeMode;
            switch (timeMode) {
                case "day" -> player.setPlayerTime(6000, false);
                case "night" -> player.setPlayerTime(18000, false);
                default -> player.resetPlayerTime();
            }
        }
        String weatherMode = data.meta.getOrDefault("weather", "auto");
        if (!weatherMode.equals(st.weatherMode)) {
            st.weatherMode = weatherMode;
            switch (weatherMode) {
                case "clear" -> player.setPlayerWeather(WeatherType.CLEAR);
                case "rain" -> player.setPlayerWeather(WeatherType.DOWNFALL);
                default -> player.resetPlayerWeather();
            }
        }
    }

    boolean canFly(Player player, IslandData data) {
        if (!sky.flags.allowed(data, player.getUniqueId(), "fly")) return false;
        boolean permitted = permissions.hasPermission(player, "aethersky.fly");
        return permitted && sky.cap(data.view(), "island_fly", 1) > 0;
    }

    private static boolean isAirborne(Player player) {
        return SpatialProbe.probePassability(player.getWorld(), NumberConversions.floor(player.getX()),
                NumberConversions.floor(player.getY() - 0.25), NumberConversions.floor(player.getZ()))
                == SpatialProbe.BlockPassability.PASSABLE;
    }

    private void leave(Player player) {
        PresenceState st = states.get(player.getUniqueId());
        if (st == null) return;
        stopFlight(player);
        if (st.borderIsland != null) {
            st.borderIsland = null;
            borders.clear(player);
        }
        if (st.climate) {
            st.climate = false;
            st.timeMode = null;
            st.weatherMode = null;
            player.resetPlayerTime();
            player.resetPlayerWeather();
        }
    }

    private void stopFlight(Player player) {
        PresenceState st = states.get(player.getUniqueId());
        if (st == null || !st.flight) return;
        st.flight = false;
        if (player.getGameMode() == GameMode.CREATIVE || player.getGameMode() == GameMode.SPECTATOR) return;
        boolean airborne = player.isFlying() || isAirborne(player);
        player.setFlying(false);
        player.setAllowFlight(false);
        if (airborne) {
            player.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, 80, 0, true, false));
            sky.teleports.protectFall(player);
            hud.setActionBar(player.getUniqueId(), FLIGHT_HUD, 65, sky.message(player, "flight"), 3000L);
        }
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
            return sky.repo.load(island.id()).thenCompose(data -> sky.lifecycle.home(player, data, "", false))
                    .exceptionally(ex -> false).thenCompose(ok -> ok ? CompletableFuture.completedFuture(true) : sky.skyWorlds.spawn(player));
        }).thenCompose(ok -> {
            if (!ok || sky.config.costs().rescueMinor() == 0) return CompletableFuture.<Void>completedFuture(null);
            return sky.spend(id, null, sky.config.costs().rescueMinor(), "rescue", () -> CompletableFuture.completedFuture(null));
        }).exceptionally(ex -> sky.commands.failure(player, ex));
    }

    CompletableFuture<Void> evict(Player player, UUID island) {
        return sky.plugin.scheduler().supplyOnEntity(player, () -> {
            Island current = sky.at(player.getLocation());
            return current == null || !current.id().equals(island) ? CompletableFuture.completedFuture(true) : sky.skyWorlds.spawn(player);
        }).thenCompose(task -> task).thenAccept(done -> {
            if (!done) throw new SkyProblem("errors.evict");
        });
    }

    CompletableFuture<Void> evictAll(UUID island) {
        var futures = new ArrayList<CompletableFuture<Void>>();
        for (UUID id : sky.repo.directory.onlinePlayersOnIsland(island)) {
            Player player = online.get(id);
            if (player != null) futures.add(evict(player, island));
        }
        return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new));
    }

    @EventHandler(ignoreCancelled = true)
    public void portal(PlayerPortalEvent e) {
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
                    else if (Boolean.TRUE.equals(ok)) player.sendMessage(sky.commands.link(player, sky.text(player, "back"), "go", ""));
                });
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent e) {
        World toWorld = e.getTo().getWorld();
        if (toWorld == null || !sky.skyWorlds.managed(toWorld)) return;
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
        if (!sky.enter(data, e.getPlayer().getUniqueId()) && !e.getPlayer().hasPermission("aethersky.bypass")) {
            e.setCancelled(true);
            e.getPlayer().sendMessage(sky.message(e.getPlayer(), "errors.locked"));
            return;
        }
        sky.plugin.scheduler().deferOnEntity(e.getPlayer(), () -> update(e.getPlayer(), true), null);
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        Player p = event.getPlayer();
        if (!sky.ready() || !sky.managed(p.getWorld().getUID())) return;
        if (event.isBedSpawn() || event.isAnchorSpawn()) {
            Island bedIsland = sky.at(event.getRespawnLocation());
            if (bedIsland != null && !sky.lifecycle.frozen.contains(bedIsland.id())) return;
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
}
