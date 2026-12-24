package com.aether.sky.app;

import com.aether.sky.api.Island;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFertilizeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.entity.AreaEffectCloudApplyEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.jspecify.annotations.Nullable;

final class WorldRules implements Listener {
    private final SkyRuntime sky;
    private final ProtectionGate gate;

    WorldRules(SkyRuntime sky) {
        this.sky = sky;
        gate = sky.gate;
    }

    static @Nullable Player player(@Nullable Entity entity) {
        if (entity instanceof Player p) return p;
        if (entity instanceof Projectile shot && shot.getShooter() instanceof Player p) return p;
        if (entity instanceof Tameable pet && pet.getOwner() instanceof Player p) return p;
        if (entity instanceof AreaEffectCloud cloud && cloud.getSource() instanceof Player p) return p;
        return null;
    }

    private @Nullable Island origin(Block block) {
        return gate.active(block.getX(), block.getZ());
    }

    private boolean mark(Island island, Block target) {
        if (!island.area().contains(target.getX(), target.getZ())) return false;
        sky.journal.mark(island.id(), target.getWorld(), target.getX(), target.getZ());
        return true;
    }

    @EventHandler(ignoreCancelled = true)
    public void flow(BlockFromToEvent event) {
        var from = event.getBlock();
        if (!sky.managed(from.getWorld().getUID())) return;
        var island = origin(from);
        if (island == null || !gate.rule(island, "fluid") || !mark(island, event.getToBlock())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void spread(BlockSpreadEvent e) {
        if (!sky.managed(e.getBlock().getWorld().getUID())) return;
        var island = origin(e.getSource());
        if (island == null || !mark(island, e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void form(BlockFormEvent e) { if (!gate.mark(e.getBlock())) e.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void grow(BlockGrowEvent e) { if (!gate.mark(e.getBlock())) e.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void fertilize(BlockFertilizeEvent e) {
        if (!sky.managed(e.getBlock().getWorld().getUID())) return;
        if (e.getPlayer() != null && !gate.allow(e.getPlayer(), e.getBlock().getLocation(), "place", true)) {
            e.setCancelled(true);
            return;
        }
        var island = origin(e.getBlock());
        if (island == null) e.setCancelled(true);
        else e.getBlocks().removeIf(state -> !mark(island, state.getBlock()));
    }

    @EventHandler(ignoreCancelled = true)
    public void tree(StructureGrowEvent e) {
        if (!sky.managed(e.getWorld().getUID())) return;
        var island = origin(e.getLocation().getBlock());
        if (island == null) e.setCancelled(true);
        else e.getBlocks().removeIf(state -> !mark(island, state.getBlock()));
    }

    @EventHandler(ignoreCancelled = true)
    public void piston(BlockPistonExtendEvent e) {
        if (!pistonAllowed(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void retract(BlockPistonRetractEvent e) {
        if (!pistonAllowed(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true);
    }

    private boolean pistonAllowed(Block piston, java.util.List<Block> moved, org.bukkit.block.BlockFace face) {
        if (!sky.managed(piston.getWorld().getUID())) return true;
        var island = origin(piston);
        if (island == null || !gate.rule(island, "pistons") || !mark(island, piston.getRelative(face))) return false;
        for (Block block : moved) {
            if (!mark(island, block) || !mark(island, block.getRelative(face))) return false;
        }
        return true;
    }

    @EventHandler(ignoreCancelled = true)
    public void hopper(InventoryMoveItemEvent e) {
        Location from = e.getSource().getLocation(), to = e.getDestination().getLocation();
        if (from == null || to == null) return;
        if (!sky.managed(from.getWorld().getUID())) {
            if (sky.managed(to.getWorld().getUID())) e.setCancelled(true);
            return;
        }
        var island = gate.active(from.getBlockX(), from.getBlockZ());
        if (island == null || from.getWorld() != to.getWorld()
                || !island.area().contains(to.getBlockX(), to.getBlockZ())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void ignite(BlockIgniteEvent e) {
        if (e.getPlayer() != null) {
            if (!gate.allow(e.getPlayer(), e.getBlock().getLocation(), "place", true)) e.setCancelled(true);
        } else if (!natural(e.getBlock(), "fire")) e.setCancelled(true);
    }

    private boolean natural(Block block, String key) {
        if (!sky.managed(block.getWorld().getUID())) return true;
        var island = origin(block);
        return island != null && gate.rule(island, key) && mark(island, block);
    }

    @EventHandler(ignoreCancelled = true)
    public void burn(BlockBurnEvent e) {
        if (!natural(e.getBlock(), "fire")) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void explosion(EntityExplodeEvent e) { explosion(e.getLocation(), e.blockList()); }

    @EventHandler(ignoreCancelled = true)
    public void explosion(BlockExplodeEvent e) { explosion(e.getBlock().getLocation(), e.blockList()); }

    private void explosion(Location origin, java.util.List<Block> blocks) {
        if (!sky.managed(origin.getWorld().getUID())) return;
        var island = gate.active(origin.getBlockX(), origin.getBlockZ());
        if (island == null || !gate.rule(island, "explosion")) blocks.clear();
        else blocks.removeIf(block -> !mark(island, block));
    }

    @EventHandler(ignoreCancelled = true)
    public void portal(PortalCreateEvent e) {
        if (!sky.managed(e.getWorld().getUID())) return;
        if (e.getReason() != PortalCreateEvent.CreateReason.FIRE) {
            e.setCancelled(true);
            return;
        }
        if (e.getBlocks().isEmpty()) return;
        var island = origin(e.getBlocks().getFirst().getBlock());
        for (var state : e.getBlocks()) {
            if (island == null || !mark(island, state.getBlock())) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void spawn(EntitySpawnEvent e) {
        var pos = e.getLocation();
        if (!sky.managed(pos.getWorld().getUID()) || e.getEntity() instanceof Player || sky.snapshots.restoring(e.getEntity())) return;
        var island = gate.active(pos.getBlockX(), pos.getBlockZ());
        if (island == null || e.getEntity() instanceof EnderDragon || e instanceof CreatureSpawnEvent && !gate.rule(island, "spawn")) {
            e.setCancelled(true);
            return;
        }
        sky.journal.mark(island.id(), pos.getWorld(), pos.getBlockX(), pos.getBlockZ());
    }

    @EventHandler(ignoreCancelled = true)
    public void change(EntityChangeBlockEvent e) {
        Block block = e.getBlock();
        if (!sky.managed(block.getWorld().getUID())) return;
        boolean farmland = block.getType() == org.bukkit.Material.FARMLAND;
        if (farmland && !gate.rule(block.getLocation(), "trample")) {
            e.setCancelled(true);
            return;
        }
        Player actor = player(e.getEntity());
        if (actor != null) {
            String key = farmland ? "farmland" : ProtectionGate.breakKey(block.getType());
            if (!gate.allow(actor, block.getLocation(), key, true)) e.setCancelled(true);
        } else if (!natural(block, "mob_grief")) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent e) {
        Entity target = e.getEntity();
        if (!sky.managed(target.getWorld().getUID())) return;
        Location pos = target.getLocation();
        boolean blast = e.getCause() == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION
                || e.getCause() == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION;
        if (blast && !gate.rule(pos, "explosion_damage")) e.setCancelled(true);
        if (target instanceof Player p && protectedVisitor(p, "visitor_safe")) e.setCancelled(true);
        if (e.isCancelled() || !(e instanceof EntityDamageByEntityEvent attack)) return;
        attack(attack, target, pos);
    }

    private void attack(EntityDamageByEntityEvent attack, Entity target, Location pos) {
        Player actor = player(attack.getDamager());
        if (actor == null || actor.equals(target)) return;
        String key = target instanceof Hanging ? "entity_break" : "damage_entity";
        if (target instanceof Player ? !gate.pvp(actor, pos) : !gate.allow(actor, pos, key, false)) attack.setCancelled(true);
    }

    private boolean protectedVisitor(Player p, String key) {
        var island = sky.at(p.getLocation());
        if (island == null) return false;
        var data = sky.repo.cached(island.id());
        return data == null || (!data.members.containsKey(p.getUniqueId()) && !data.coop(p.getUniqueId()) && sky.flags.rule(data, key));
    }

    @EventHandler
    public void death(PlayerDeathEvent e) {
        if (!protectedVisitor(e.getPlayer(), "visitor_keep")) return;
        e.setKeepInventory(true);
        e.setKeepLevel(true);
        e.getDrops().clear();
        e.setDroppedExp(0);
    }

    @EventHandler(ignoreCancelled = true)
    public void potion(PotionSplashEvent e) {
        var potion = e.getPotion();
        if (!sky.managed(potion.getWorld().getUID()) || !(potion.getShooter() instanceof Player actor)) return;
        if (!harmful(potion.getEffects())) return;
        for (var target : e.getAffectedEntities()) {
            if (target instanceof Player && !target.equals(actor) && !gate.pvp(actor, target.getLocation())) e.setIntensity(target, 0);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void cloud(AreaEffectCloudApplyEvent e) {
        var cloud = e.getEntity();
        if (!sky.managed(cloud.getWorld().getUID()) || !(cloud.getSource() instanceof Player actor)) return;
        var base = cloud.getBasePotionType();
        if (!harmful(cloud.getCustomEffects()) && (base == null || !harmful(base.getPotionEffects()))) return;
        e.getAffectedEntities().removeIf(entity -> entity instanceof Player && !entity.equals(actor) && !gate.pvp(actor, entity.getLocation()));
    }

    private static boolean harmful(java.util.Collection<org.bukkit.potion.PotionEffect> effects) {
        return effects.stream().anyMatch(effect -> effect.getType().getEffectCategory() == org.bukkit.potion.PotionEffectType.Category.HARMFUL);
    }
}
