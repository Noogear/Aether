package com.aether.sky.app.protection;

import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.ActionTargetClassifier.Match;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import com.aether.sky.app.world.WorldDirectory.WorldEntry;
import com.destroystokyo.paper.event.player.PlayerPickupExperienceEvent;
import io.papermc.paper.event.entity.EntityBreakByEntityEvent;
import io.papermc.paper.event.entity.EntityBreakEvent;
import io.papermc.paper.event.player.PlayerItemFrameChangeEvent;
import org.bukkit.entity.Egg;
import org.bukkit.entity.Snowball;
import org.bukkit.entity.ThrownExpBottle;
import org.bukkit.entity.ThrownPotion;
import org.bukkit.entity.WindCharge;
import org.bukkit.event.entity.EntityTameEvent;
import org.bukkit.event.entity.EntityToggleGlideEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerShearEntityEvent;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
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
import org.bukkit.event.hanging.HangingBreakEvent;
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
    public void onHangingBreak(HangingBreakEvent e) {
        var source = e instanceof HangingBreakByEntityEvent by ? direct(by.getDamageSource(), by.getRemover()) : null;
        boolean blast = e.getCause() == HangingBreakEvent.RemoveCause.EXPLOSION;
        if (!gate.mayBreak(e.getEntity(), source, blast, e.getCause() == HangingBreakEvent.RemoveCause.ENTITY)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onVehicleDestroy(VehicleDestroyEvent e) {
        if (e.getAttacker() != null && !gate.mayBreak(e.getVehicle(), e.getAttacker(), false, true)) e.setCancelled(true);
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
        if (entry == null && gate.outside(e.getPlayer(), dim, NumberConversions.floor(target.getX()),
                NumberConversions.floor(target.getZ()), Key.INTERACT)) return;
        if (entry == null || entry.frozen()) {
            e.setCancelled(true);
            gate.deny(e.getPlayer(), entry, null);
            return;
        }
        var policy = entry.access().policy(dim.index());
        var rights = entry.access().permissions(e.getPlayer().getUniqueId());
        if (policy.classifier().unrestricted(rights, dim.index(), ActionSlot.INTERACT_ENTITY)) return;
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
        if (sourceWorld != null && !fishAt(p, p, sourceWorld, source, false, false)) {
            e.setCancelled(true);
            return;
        }
        var dim = gate.worlds.find(target.getWorld());
        if (dim == null) return;
        int x = NumberConversions.floor(target.getX()), z = NumberConversions.floor(target.getZ());
        boolean same = dim == sourceWorld && source != null && source.island().area().contains(x, z);
        if (same && !(target instanceof Player)) return;
        if (!fishAt(p, target, dim, same ? source : gate.entry(x, z), same, target instanceof Player)) e.setCancelled(true);
    }

    private boolean fishAt(Player player, Entity target, WorldEntry dim, @Nullable Entry entry, boolean checked, boolean combat) {
        if (entry == null) {
            int x = NumberConversions.floor(target.getX()), z = NumberConversions.floor(target.getZ());
            return gate.outside(player, dim, x, z, Key.FISH) && (!combat || gate.outside(player, dim, x, z, Key.PVP))
                    || gate.deny(player, null, null);
        }
        if (entry.frozen()) return gate.deny(player, entry, null);
        var policy = entry.access().policy(dim.index());
        if (!checked && !gate.allow(player, dim, entry, policy.classifier().fixed(Key.FISH), true)) return false;
        return !combat || gate.pvp(player, entry, dim, policy);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntityBreak(EntityBreakEvent e) {
        var source = e instanceof EntityBreakByEntityEvent by ? direct(by.getDamageSource(), by.getRemover()) : null;
        boolean blast = e.getCause() == EntityBreakEvent.RemoveCause.EXPLOSION;
        if (!gate.mayBreak(e.getEntity(), source, blast, e.getCause() == EntityBreakEvent.RemoveCause.ENTITY)) e.setCancelled(true);
    }

    private static @Nullable Entity direct(org.bukkit.damage.@Nullable DamageSource damage, @Nullable Entity remover) {
        var direct = damage == null ? null : damage.getDirectEntity();
        return direct == null ? remover : direct;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFrame(PlayerItemFrameChangeEvent e) {
        if (!allowEntity(e.getPlayer(), e.getItemFrame(), Key.ENTITY_BREAK)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onVehicleDamage(VehicleDamageEvent e) {
        if (e.getAttacker() != null && !gate.mayBreak(e.getVehicle(), e.getAttacker(), false, true)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onVehicleEnter(VehicleEnterEvent e) {
        if (e.getEntered() instanceof Player p && !allowEntity(p, e.getVehicle(), Key.VEHICLE)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onShear(PlayerShearEntityEvent e) {
        if (!allowEntity(e.getPlayer(), e.getEntity(), Key.BREED)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onTame(EntityTameEvent e) {
        if (e.getOwner() instanceof Player p && !allowEntity(p, e.getEntity(), Key.BREED)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onExperience(PlayerPickupExperienceEvent e) {
        if (!allowEntity(e.getPlayer(), e.getExperienceOrb(), Key.EXPERIENCE_PICKUP)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onGlide(EntityToggleGlideEvent e) {
        if (e.isGliding() && e.getEntity() instanceof Player p && !allowEntity(p, p, Key.ELYTRA_GLIDE)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onLaunch(ProjectileLaunchEvent e) {
        var shot = e.getEntity();
        Key permission = switch (shot) {
            case ThrownExpBottle ignored -> Key.EXP_BOTTLE;
            case ThrownPotion ignored -> Key.PROJECTILE_THROW;
            case Egg ignored -> Key.PROJECTILE_THROW;
            case Snowball ignored -> Key.PROJECTILE_THROW;
            case WindCharge ignored -> Key.PROJECTILE_THROW;
            default -> null;
        };
        if (permission != null && shot.getShooter() instanceof Player p && !allowEntity(p, shot, permission)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onProjectileHit(ProjectileHitEvent e) {
        Block hit = e.getHitBlock();
        if (hit == null) return;
        var dim = gate.worlds.find(hit.getWorld());
        if (dim == null) return;
        var entry = gate.entry(hit.getX(), hit.getZ());
        if (!gate.sky.ready() || entry != null && entry.frozen()) {
            e.setCancelled(true);
            return;
        }
        if (entry == null) {
            var match = gate.flags.policy(dim.index()).classifier().projectile(hit.getType());
            if (!outsideHit(e.getEntity(), dim, hit, match)) e.setCancelled(true);
            return;
        }
        var match = entry.access().policy(dim.index()).classifier().projectile(hit.getType());
        if (match == null || match.exempt()) return;
        var actor = IslandProtection.responsiblePlayer(e.getEntity());
        boolean allowed = actor == null ? gate.sameOrigin(dim, entry, e.getEntity().getOrigin(), Key.PROJECTILE_THROW)
                : gate.allow(actor, dim, entry, match, true);
        if (!allowed) e.setCancelled(true);
    }

    private boolean outsideHit(Entity shot, WorldEntry dim, Block hit, @Nullable Match match) {
        var actor = IslandProtection.responsiblePlayer(shot);
        if (actor == null && !gate.sameOrigin(dim, null, shot.getOrigin(), Key.PROJECTILE_THROW)) return false;
        return match == null || match.exempt()
                ? gate.outside(actor, dim, hit.getX(), hit.getZ(), Key.PROJECTILE_THROW)
                : gate.outside(actor, dim, hit.getX(), hit.getZ(), match);
    }
}
