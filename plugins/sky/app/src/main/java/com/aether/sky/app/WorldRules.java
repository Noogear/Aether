package com.aether.sky.app;

import com.aether.sky.app.ActionTargetClassifier.Key;
import com.aether.sky.app.IslandGridDirectory.Entry;
import com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Tameable;
import org.bukkit.util.NumberConversions;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFertilizeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.block.EntityBlockFormEvent;
import org.bukkit.event.entity.AreaEffectCloudApplyEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Set;

final class WorldRules implements Listener {
    private static final int TREE_MARGIN = 16;
    private static final Set<SpawnReason> NATURAL_SPAWNS = Set.of(
            SpawnReason.NATURAL, SpawnReason.JOCKEY, SpawnReason.PATROL, SpawnReason.RAID,
            SpawnReason.REINFORCEMENTS, SpawnReason.DEFAULT, SpawnReason.LIGHTNING
    );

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

    private boolean rule(Entry entry, String key, Key action) {
        var data = sky.repo.cached(entry);
        return data != null && sky.flags.policy(key).rule(data, key, action);
    }

    @EventHandler(ignoreCancelled = true)
    public void flow(BlockFromToEvent event) {
        Block from = event.getBlock();
        String key = sky.skyWorlds.canonicalKey(from.getWorld());
        if (key == null) return;
        int x = from.getX(), z = from.getZ();
        var entry = gate.active(x, z);
        if (entry == null || !rule(entry, key, Key.FLUID) || !containsFlow(entry, event, x, z)) event.setCancelled(true);
    }

    static boolean containsFlow(Entry entry, BlockFromToEvent event, int x, int z) {
        var area = entry.island.area();
        var face = event.getFace();
        if (face != BlockFace.SELF) return area.contains(x + face.getModX(), z + face.getModZ());
        // Explicit destinations (including dragon eggs) have no directional offset.
        Block to = event.getToBlock();
        return area.contains(to.getX(), to.getZ());
    }

    @EventHandler(ignoreCancelled = true)
    public void spread(BlockSpreadEvent e) {
        Block to = e.getBlock();
        if (!sky.skyWorlds.managed(to.getWorld())) return;
        Block from = e.getSource();
        var entry = gate.active(from.getX(), from.getZ());
        if (entry == null || !entry.island.area().contains(to.getX(), to.getZ())) e.setCancelled(true);
    }

    private boolean canForm(@Nullable Player actor, @Nullable Entry entry, String key) {
        if (actor == null) return entry != null && !entry.frozen();
        if (entry == null) return gate.deny(actor, null, null);
        var policy = sky.flags.policy(key);
        return gate.allow(actor, key, policy, entry, policy.classifier().fixed(Key.PLACE), true);
    }

    @EventHandler(ignoreCancelled = true)
    public void entityForm(EntityBlockFormEvent e) {
        Block block = e.getBlock();
        String key = sky.skyWorlds.canonicalKey(block.getWorld());
        if (key == null) return;
        if (!canForm(player(e.getEntity()), gate.entry(block.getX(), block.getZ()), key)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void fertilize(BlockFertilizeEvent e) {
        Block b = e.getBlock();
        String key = sky.skyWorlds.canonicalKey(b.getWorld());
        if (key == null) return;
        var entry = gate.entry(b.getX(), b.getZ());
        if (!canForm(e.getPlayer(), entry, key)) {
            e.setCancelled(true);
            return;
        }
        var area = entry.island.area();
        e.getBlocks().removeIf(state -> !area.contains(state.getX(), state.getZ()));
    }

    @EventHandler(ignoreCancelled = true)
    public void tree(StructureGrowEvent e) {
        World w = e.getWorld();
        if (!sky.skyWorlds.managed(w)) return;
        Location loc = e.getLocation();
        int ox = loc.getBlockX(), oz = loc.getBlockZ();
        var entry = gate.active(ox, oz);
        if (entry == null) {
            e.setCancelled(true);
            return;
        }
        var area = entry.island.area();
        if (ox - TREE_MARGIN >= area.minX() && ox + TREE_MARGIN <= area.maxX()
                && oz - TREE_MARGIN >= area.minZ() && oz + TREE_MARGIN <= area.maxZ()) {
            return;
        }
        e.getBlocks().removeIf(state -> !area.contains(state.getX(), state.getZ()));
    }

    @EventHandler(ignoreCancelled = true) public void piston(BlockPistonExtendEvent e) { if (!pistonAllowed(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void retract(BlockPistonRetractEvent e) { if (!pistonAllowed(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true); }

    private boolean pistonAllowed(Block piston, List<Block> moved, BlockFace face) {
        String key = sky.skyWorlds.canonicalKey(piston.getWorld());
        if (key == null) return true;
        var entry = gate.active(piston.getX(), piston.getZ());
        if (entry == null || !rule(entry, key, Key.PISTONS)) return false;
        int dx = face.getModX(), dz = face.getModZ();
        var area = entry.island.area();
        if (!area.contains(piston.getX() + dx, piston.getZ() + dz)) return false;
        for (Block block : moved) {
            int bx = block.getX(), bz = block.getZ();
            if (!area.contains(bx, bz) || !area.contains(bx + dx, bz + dz)) return false;
        }
        return true;
    }

    @EventHandler(ignoreCancelled = true)
    public void ignite(BlockIgniteEvent e) {
        Block b = e.getBlock();
        if (e.getPlayer() != null) {
            if (!gate.allow(e.getPlayer(), b.getWorld(), b.getX(), b.getZ(), Key.PLACE)) e.setCancelled(true);
        } else if (!fire(b)) e.setCancelled(true);
    }

    private boolean fire(Block block) {
        String key = sky.skyWorlds.canonicalKey(block.getWorld());
        if (key == null) return true;
        var entry = gate.active(block.getX(), block.getZ());
        return entry != null && rule(entry, key, Key.FIRE);
    }

    @EventHandler(ignoreCancelled = true)
    public void burn(BlockBurnEvent e) {
        if (!fire(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void explosion(EntityExplodeEvent e) {
        Location o = e.getLocation();
        explosion(o.getWorld(), o.getBlockX(), o.getBlockZ(), e.blockList());
    }

    @EventHandler(ignoreCancelled = true)
    public void explosion(BlockExplodeEvent e) {
        Block b = e.getBlock();
        explosion(b.getWorld(), b.getX(), b.getZ(), e.blockList());
    }

    private void explosion(@Nullable World w, int ox, int oz, List<Block> blocks) {
        String key = w == null ? null : sky.skyWorlds.canonicalKey(w);
        if (key == null) return;
        var entry = gate.active(ox, oz);
        if (entry == null || !rule(entry, key, Key.EXPLOSION)) {
            blocks.clear();
            return;
        }
        var area = entry.island.area();
        blocks.removeIf(block -> !area.contains(block.getX(), block.getZ()));
    }

    @EventHandler(ignoreCancelled = true)
    public void portal(PortalCreateEvent e) {
        World w = e.getWorld();
        if (!sky.skyWorlds.managed(w)) return;
        if (e.getReason() != PortalCreateEvent.CreateReason.FIRE) {
            e.setCancelled(true);
            return;
        }
        if (e.getBlocks().isEmpty()) return;
        var first = e.getBlocks().getFirst();
        var entry = gate.active(first.getX(), first.getZ());
        if (entry == null) {
            e.setCancelled(true);
            return;
        }
        var area = entry.island.area();
        for (var state : e.getBlocks()) {
            if (!area.contains(state.getX(), state.getZ())) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void preSpawn(PreCreatureSpawnEvent e) {
        if (!NATURAL_SPAWNS.contains(e.getReason())) return;
        Location loc = e.getSpawnLocation();
        World w = loc.getWorld();
        String key = w == null ? null : sky.skyWorlds.canonicalKey(w);
        if (key == null) return;
        var entry = gate.active(loc.getBlockX(), loc.getBlockZ());
        if (entry == null || !rule(entry, key, Key.SPAWN)) {
            e.setCancelled(true);
            e.setShouldAbortSpawn(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void spawn(EntitySpawnEvent e) {
        Entity ent = e.getEntity();
        String key = sky.skyWorlds.canonicalKey(ent.getWorld());
        if (key == null || ent instanceof Player || sky.snapshots.restoring(ent)) return;
        var entry = gate.active(NumberConversions.floor(ent.getX()), NumberConversions.floor(ent.getZ()));
        if (entry == null || ent instanceof EnderDragon
                || (e instanceof CreatureSpawnEvent cs && NATURAL_SPAWNS.contains(cs.getSpawnReason())
                && !rule(entry, key, Key.SPAWN))) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void change(EntityChangeBlockEvent e) {
        Block block = e.getBlock();
        String key = sky.skyWorlds.canonicalKey(block.getWorld());
        if (key == null) return;
        var entry = gate.entry(block.getX(), block.getZ());
        Player actor = player(e.getEntity());
        if (entry == null || entry.frozen()) {
            e.setCancelled(true);
            if (actor != null) gate.deny(actor, entry, null);
            return;
        }
        var policy = sky.flags.policy(key);
        var c = policy.classifier();
        var type = block.getType();
        String id = c.customPhysical() || actor != null && c.customBreak() ? gate.blocks.identify(block) : null;
        var physical = c.classifyPhysical(type, id);
        if (actor == null) {
            if (!naturalChange(entry, key, policy, physical)) e.setCancelled(true);
            return;
        }
        var pair = physical.rule() != null ? physical : c.classifyBreak(type, id);
        if (!gate.allow(actor, key, policy, entry, pair, true)) e.setCancelled(true);
    }

    private boolean naturalChange(Entry entry, String key, IslandPolicy policy, ActionTargetClassifier.Match physical) {
        var data = sky.repo.cached(entry);
        if (data == null) return false;
        var access = data.world(key);
        return (physical.rule() == null || policy.rule(access, physical.rule()))
                && policy.rule(access, policy.classifier().fixed(Key.MOB_GRIEF).primary());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent e) {
        Entity target = e.getEntity();
        String key = sky.skyWorlds.canonicalKey(target.getWorld());
        if (key == null) return;
        boolean blast = isBlast(e.getCause());
        Player actor = attackerOf(e, target);
        if (!blast && !(target instanceof Player) && actor == null) return;
        var entry = gate.entry(NumberConversions.floor(target.getX()), NumberConversions.floor(target.getZ()));
        if (entry == null || entry.frozen()) {
            if (blast || actor != null) e.setCancelled(true);
            if (!blast && actor != null) gate.deny(actor, entry, null);
            return;
        }
        if (!damageAllowed(blast, actor, target, entry, key)) e.setCancelled(true);
    }

    private static boolean isBlast(EntityDamageEvent.DamageCause cause) {
        return cause == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION
                || cause == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION;
    }

    private static @Nullable Player attackerOf(EntityDamageEvent e, Entity target) {
        if (!(e instanceof EntityDamageByEntityEvent attack)) return null;
        Player actor = player(attack.getDamager());
        return actor == null || actor.equals(target) ? null : actor;
    }

    private boolean damageAllowed(boolean blast, @Nullable Player actor, Entity target, Entry entry, String key) {
        var policy = sky.flags.policy(key);
        var c = policy.classifier();
        var data = sky.repo.cached(entry);
        var access = data == null ? null : data.world(key);
        if (blast && (data == null || !policy.rule(access, c.fixed(Key.EXPLOSION_DAMAGE).primary()))) return false;
        if (target instanceof Player p && (data == null || protectedVisitor(p, data, access, policy, Key.VISITOR_SAFE))) return false;
        if (actor == null) return true;
        var match = target instanceof Player ? c.fixed(Key.PVP) : c.classifyDamageEntity(target);
        return gate.check(actor, policy, entry, access, match, true);
    }

    private boolean blockedEffect(Player actor, Entity target) {
        if (target.equals(actor)) return false;
        String key = sky.skyWorlds.canonicalKey(target.getWorld());
        if (key == null) return false;
        var entry = gate.entry(NumberConversions.floor(target.getX()), NumberConversions.floor(target.getZ()));
        if (entry == null) {
            gate.deny(actor, null, null);
            return true;
        }
        var policy = sky.flags.policy(key);
        var c = policy.classifier();
        var match = target instanceof Player ? c.fixed(Key.PVP) : c.classifyDamageEntity(target);
        return !gate.allow(actor, key, policy, entry, match, true);
    }

    private static boolean protectedVisitor(Player p, IslandData data, IslandData.@Nullable WorldAccess access,
                                              IslandPolicy policy, Key rule) {
        var id = p.getUniqueId();
        return !data.members.containsKey(id) && !data.coop(id) && policy.rule(access, policy.classifier().fixed(rule).primary());
    }

    @EventHandler
    public void death(PlayerDeathEvent e) {
        Player p = e.getPlayer();
        String key = sky.skyWorlds.canonicalKey(p.getWorld());
        if (key == null) return;
        var entry = gate.active(NumberConversions.floor(p.getX()), NumberConversions.floor(p.getZ()));
        if (entry == null) return;
        var data = sky.repo.cached(entry);
        if (data != null && !protectedVisitor(p, data, data.world(key), sky.flags.policy(key), Key.VISITOR_KEEP)) return;
        e.setKeepInventory(true);
        e.setKeepLevel(true);
        e.getDrops().clear();
        e.setDroppedExp(0);
    }

    @EventHandler(ignoreCancelled = true)
    public void potion(PotionSplashEvent e) {
        var potion = e.getPotion();
        if (!sky.skyWorlds.managed(potion.getWorld()) || !(potion.getShooter() instanceof Player actor)) return;
        if (!harmful(potion.getEffects())) return;
        for (org.bukkit.entity.LivingEntity target : e.getAffectedEntities()) {
            if (blockedEffect(actor, target)) e.setIntensity(target, 0);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void cloud(AreaEffectCloudApplyEvent e) {
        var cloud = e.getEntity();
        if (!sky.skyWorlds.managed(cloud.getWorld()) || !(cloud.getSource() instanceof Player actor)) return;
        var base = cloud.getBasePotionType();
        if (!harmful(cloud.getCustomEffects()) && (base == null || !harmful(base.getPotionEffects()))) return;
        e.getAffectedEntities().removeIf(entity -> blockedEffect(actor, entity));
    }

    private static boolean harmful(Collection<PotionEffect> effects) {
        for (PotionEffect effect : effects) {
            if (effect.getType().getEffectCategory() == PotionEffectType.Category.HARMFUL) return true;
        }
        return false;
    }
}
