package com.aether.sky.app.runtime;

import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.gameplay.cooldown.Cooldown;
import com.aether.gameplay.cooldown.CooldownStore;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandGridDirectory;
import com.aether.sky.app.world.WorldDirectory;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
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

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityDamage(EntityDamageEvent event) {
        if (event.getCause() != EntityDamageEvent.DamageCause.VOID || !(event.getEntity() instanceof Player p)) return;
        if (!sky.worldDirectory.managed(p.getWorld()) || sky.presence.bypass(p)) return;
        event.setCancelled(true);
        if (sky.ready()) sky.presence.rescue(p, sky.repo.directory.position(p.getUniqueId()));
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
        var entry = sky.repo.directory.atEntry(e.getTo().getBlockX(), e.getTo().getBlockZ());
        if (entry == null) {
            if (sky.presence.bypass(e.getPlayer())) sky.presence.scheduleRefresh(e.getPlayer().getUniqueId(), true);
            else e.setCancelled(true);
            return;
        }
        if (entry.frozen()) {
            e.setCancelled(true);
            return;
        }
        Player player = e.getPlayer();
        if (canEnter(player, entry, dim)) {
            sky.presence.scheduleRefresh(player.getUniqueId(), true);
            return;
        }
        e.setCancelled(true);
        player.sendMessage(sky.message("errors.locked"));
    }

    @EventHandler
    public void onPlayerRespawn(PlayerRespawnEvent event) {
        Player p = event.getPlayer();
        if (!sky.ready() || !sky.worldDirectory.managed(p.getWorld())) return;
        sky.presence.scheduleRefresh(p.getUniqueId(), true);
        if (event.isBedSpawn() || event.isAnchorSpawn()) {
            Location bed = event.getRespawnLocation();
            var dim = sky.worldDirectory.find(bed.getWorld());
            if (dim != null) {
                var entry = sky.gate.active(bed.getBlockX(), bed.getBlockZ());
                if (entry != null && canEnter(p, entry, dim)) return;
            }
        }
        Island island = sky.member(p.getUniqueId());
        IslandData data = island == null ? null : sky.repo.active(island.id());
        if (data != null) {
            String primary = data.meta().getOrDefault("primary", "main");
            IslandSpot spot = data.homes().get(primary);
            if (spot != null) {
                event.setRespawnLocation(spot.location(sky));
                return;
            }
        }
        event.setRespawnLocation(sky.spawn.location());
    }

    private boolean canEnter(Player player, IslandGridDirectory.Entry entry, WorldDirectory.WorldEntry dim) {
        UUID id = player.getUniqueId();
        return entry.access().mayEnter(dim.index(), id)
                || sky.presence.bypass(player)
                || !entry.access().banned(id) && sky.invitations.invited(entry, id);
    }
}
