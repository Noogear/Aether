package com.aether.sky.app.protection;

import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.policy.ProtectionRuleConfig.ActionSlot;
import com.aether.sky.app.world.WorldDirectory.WorldEntry;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityEnterLoveModeEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.entity.PlayerLeashEntityEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEntityEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerUnleashEntityEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

final class EntityInteractionListener implements Listener {
    private final IslandProtection gate;

    EntityInteractionListener(IslandProtection gate) { this.gate = gate; }

    private boolean allowEntity(Player player, Entity target, Key action) {
        return gate.allow(player, target.getWorld(), NumberConversions.floor(target.getX()),
                NumberConversions.floor(target.getZ()), action);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerDropItem(PlayerDropItemEvent e) {
        if (!allowEntity(e.getPlayer(), e.getItemDrop(), Key.DROP)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntityPickupItem(EntityPickupItemEvent e) {
        if (e.getEntity() instanceof Player p && !allowEntity(p, e.getItem(), Key.PICKUP)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onHangingPlace(HangingPlaceEvent e) {
        Player p = e.getPlayer();
        if (p == null) return;
        Block b = e.getBlock();
        var f = e.getBlockFace();
        if (!gate.allow(p, b.getWorld(), b.getX() + f.getModX(), b.getZ() + f.getModZ(), Key.ENTITY_PLACE)) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntityPlace(EntityPlaceEvent e) {
        if (e.getPlayer() != null && !allowEntity(e.getPlayer(), e.getEntity(), Key.ENTITY_PLACE)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onHangingBreakByEntity(HangingBreakByEntityEvent e) {
        Player p = IslandProtection.responsiblePlayer(e.getRemover());
        if (p != null && !allowEntity(p, e.getEntity(), Key.ENTITY_BREAK)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onVehicleDestroy(VehicleDestroyEvent e) {
        Player p = IslandProtection.responsiblePlayer(e.getAttacker());
        if (p != null && !allowEntity(p, e.getVehicle(), Key.ENTITY_BREAK)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerArmorStandManipulate(PlayerArmorStandManipulateEvent e) {
        if (!allowEntity(e.getPlayer(), e.getRightClicked(), Key.ENTITY_BREAK)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerLeashEntity(PlayerLeashEntityEvent e) {
        if (!allowEntity(e.getPlayer(), e.getEntity(), Key.LEASH)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerUnleashEntity(PlayerUnleashEntityEvent e) {
        if (!allowEntity(e.getPlayer(), e.getEntity(), Key.LEASH)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntityEnterLoveMode(EntityEnterLoveModeEvent e) {
        if (e.getHumanEntity() instanceof Player p && !allowEntity(p, e.getEntity(), Key.BREED)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntityMount(EntityMountEvent e) {
        if (e.getEntity() instanceof Player p && !allowEntity(p, e.getMount(), Key.VEHICLE)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerBucketEntity(PlayerBucketEntityEvent e) {
        if (!allowEntity(e.getPlayer(), e.getEntity(), Key.BUCKET)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent e) {
        Entity target = e.getRightClicked();
        var dim = gate.worlds.find(target.getWorld());
        if (dim == null) return;
        var entry = gate.entry(NumberConversions.floor(target.getX()), NumberConversions.floor(target.getZ()));
        if (entry == null || entry.frozen()) {
            e.setCancelled(true);
            gate.deny(e.getPlayer(), entry, null);
            return;
        }
        var policy = entry.access().policy(dim.index());
        var rights = entry.access().permissions(e.getPlayer().getUniqueId());
        if (rights != null && rights.unrestricted(dim.index(), ActionSlot.INTERACT_ENTITY)) return;
        ItemStack stack = e.getPlayer().getInventory().getItem(e.getHand());
        var pair = policy.classifier().classifyInteractEntity(target, stack, stack.getType(), gate.items);
        if (!gate.check(e.getPlayer(), dim, entry, rights, pair, true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPlayerFish(PlayerFishEvent e) {
        Player p = e.getPlayer();
        Entity caught = e.getCaught();
        Entity target = caught == null ? e.getHook() : caught;
        var sourceWorld = gate.worlds.find(p.getWorld());
        var source = sourceWorld == null ? null : gate.entry(NumberConversions.floor(p.getX()), NumberConversions.floor(p.getZ()));
        if (sourceWorld != null && !fishAt(p, sourceWorld, source, false, false)) {
            e.setCancelled(true);
            return;
        }
        var dim = gate.worlds.find(target.getWorld());
        if (dim == null) return;
        int x = NumberConversions.floor(target.getX()), z = NumberConversions.floor(target.getZ());
        boolean same = dim == sourceWorld && source != null && source.island().area().contains(x, z);
        if (same && !(target instanceof Player)) return;
        if (!fishAt(p, dim, same ? source : gate.entry(x, z), same, target instanceof Player)) e.setCancelled(true);
    }

    private boolean fishAt(Player player, WorldEntry dim, @Nullable Entry entry, boolean checked, boolean combat) {
        if (entry == null || entry.frozen()) return gate.deny(player, entry, null);
        var policy = entry.access().policy(dim.index());
        if (!checked && !gate.allow(player, dim, entry, policy.classifier().fixed(Key.FISH), true)) return false;
        return !combat || gate.pvp(player, entry, dim, policy);
    }
}
