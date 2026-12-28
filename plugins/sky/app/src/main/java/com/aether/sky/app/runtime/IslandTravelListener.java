package com.aether.sky.app.runtime;

import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.cooldown.Cooldown;
import com.aether.gameplay.cooldown.CooldownStore;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.IslandGridDirectory;
import com.aether.sky.app.world.WorldDirectory;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class IslandTravelListener implements Listener {
    private final SkyRuntime sky;
    private final Cooldown portalCooldown;
    private final KeyedCoalescer.SingleFlight<UUID> portaling = new KeyedCoalescer.SingleFlight<>();

    IslandTravelListener(SkyRuntime sky) {
        this.sky = sky;
        portalCooldown = sky.plugin.get(CooldownStore.class).timer("sky:portal");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        switch (event.getNewGameMode()) {
            case SURVIVAL, ADVENTURE -> sky.presence.scheduleRefresh(event.getPlayer().getUniqueId(), true);
            default -> { }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityDamage(EntityDamageEvent event) {
        if (event.getCause() != EntityDamageEvent.DamageCause.VOID || !(event.getEntity() instanceof Player p)) return;
        if (!sky.config.teleport().rescue().enabled() || !sky.worldDirectory.managed(p.getWorld()) || sky.presence.bypass(p)) return;
        event.setCancelled(true);
        if (sky.ready()) sky.presence.rescue(p, sky.repo.directory.position(p.getUniqueId()), true);
        else sky.spawn.teleport(p);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlayerPortal(PlayerPortalEvent e) {
        if (!sky.ready()) return;
        var from = e.getFrom();
        var world = sky.worldDirectory.find(from.getWorld());
        if (world == null) return;
        e.setCancelled(true);
        Player player = e.getPlayer();
        UUID id = player.getUniqueId();
        if (portaling.busy(id)) return;
        var entry = sky.gate.active(from.getBlockX(), from.getBlockZ());
        if (entry == null || !portalCooldown.tryAcquire(id, TimeUnit.SECONDS.toNanos(2))) return;
        var dim = world.dim();
        World.Environment destination = dim.environment() == World.Environment.NORMAL
                ? (e.getCause() == PlayerTeleportEvent.TeleportCause.NETHER_PORTAL ? World.Environment.NETHER : World.Environment.THE_END)
                : World.Environment.NORMAL;
        portaling.run(id, () -> sky.travel.dimension(player, entry.island(), destination))
                .whenComplete((ok, failure) -> {
                    if (failure != null) sky.feedback.failure(player, failure);
                    else if (Boolean.TRUE.equals(ok)) player.sendMessage(sky.feedback.link(sky.message("back"), "go", ""));
                });
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent e) {
        if (!sky.ready()) return;
        World toWorld = e.getTo().getWorld();
        var dim = sky.worldDirectory.find(toWorld);
        if (dim == null) return;
        Player player = e.getPlayer();
        Key permission = switch (e.getCause()) {
            case ENDER_PEARL -> Key.ENDER_PEARL;
            case CONSUMABLE_EFFECT -> Key.CHORUS_FRUIT;
            default -> null;
        };
        if (permission != null && !sky.gate.allow(player, toWorld, e.getTo().getBlockX(), e.getTo().getBlockZ(), permission)) {
            e.setCancelled(true);
            return;
        }
        var entry = sky.repo.directory.atEntry(e.getTo().getBlockX(), e.getTo().getBlockZ());
        if (entry == null) {
            if (!sky.presence.restricted(dim, e.getTo().getBlockX(), e.getTo().getBlockZ()) || sky.presence.bypass(e.getPlayer())) sky.presence.scheduleRefresh(e.getPlayer().getUniqueId(), true);
            else e.setCancelled(true);
            return;
        }
        if (entry.frozen()) {
            e.setCancelled(true);
            return;
        }
        if (canEnter(player, entry, dim)) {
            sky.presence.scheduleRefresh(player.getUniqueId(), true);
            return;
        }
        e.setCancelled(true);
        player.sendMessage(sky.message("errors.locked"));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommand(org.bukkit.event.player.PlayerCommandPreprocessEvent event) {
        var rules = sky.config.teleport().restrictions();
        if (rules.falling().isEmpty() && rules.visitors().isEmpty()) return;
        Player p = event.getPlayer();
        if (!sky.ready() || !sky.worldDirectory.managed(p.getWorld()) || sky.presence.bypass(p)) return;
        String command = com.aether.sky.app.config.SkyConfig.Restrictions.label(event.getMessage());
        boolean falling = rules.falling().contains(command) && p.getFallDistance() >= rules.threshold();
        if (!falling && !blockedVisitor(p, rules.visitors().contains(command))) return;
        event.setCancelled(true);
        p.sendMessage(sky.message(falling ? "errors.falling" : "errors.visitor-command"));
    }

    private boolean blockedVisitor(Player p, boolean restricted) {
        if (!restricted) return false;
        var at = sky.at(p.getLocation());
        return at != null && !sky.trusted(at.id(), p.getUniqueId());
    }

    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        Player p = event.getPlayer();
        if (!sky.ready() || !sky.worldDirectory.managed(p.getWorld())) return;
        sky.presence.scheduleRefresh(p.getUniqueId(), true);
        var policy = sky.config.teleport();
        if (policy.respectBed() && validBed(event)) return;
        event.setRespawnLocation(policy.respawnOnIsland() ? respawn(p) : sky.spawn.location());
    }

    private boolean validBed(PlayerRespawnEvent event) {
        if (!event.isBedSpawn() && !event.isAnchorSpawn()) return false;
        Location bed = event.getRespawnLocation();
        var dim = sky.worldDirectory.find(bed.getWorld());
        if (dim == null) return true;
        var entry = sky.gate.active(bed.getBlockX(), bed.getBlockZ());
        return entry != null && canEnter(event.getPlayer(), entry, dim);
    }

    private Location respawn(Player player) {
        Island island = sky.member(player.getUniqueId());
        IslandData data = island == null ? null : sky.repo.active(island.id());
        if (data == null) return sky.spawn.location();
        IslandSpot spot = data.homes().get(data.defaultHome(true));
        if (spot == null) return sky.spawn.location();
        String world = sky.worldDirectory.canonicalKey(spot.world());
        if (world == null || !sky.enter(data, world, player.getUniqueId())) return sky.spawn.location();
        return spot.location(sky);
    }

    private boolean canEnter(Player player, IslandGridDirectory.Entry entry, WorldDirectory.WorldEntry dim) {
        UUID id = player.getUniqueId();
        return entry.access().mayEnter(dim.index(), id)
                || sky.presence.bypass(player)
                || !entry.access().banned(id) && sky.invitations.invited(entry, id);
    }
}
