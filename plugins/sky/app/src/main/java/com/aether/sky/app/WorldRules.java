package com.aether.sky.app;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.item.InventoryOps;
import com.aether.sky.api.Island;
import com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ExperienceOrb;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Item;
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
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockGrowEvent;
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
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Set;

final class WorldRules implements Listener {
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

    /** Optional hopper listener registered only when cross-island hoppers protection is enabled. */
    static final class HopperGuard implements Listener {
        private final SkyRuntime sky;
        private final ProtectionGate gate;

        HopperGuard(SkyRuntime sky) {
            this.sky = sky;
            gate = sky.gate;
        }

        @EventHandler(ignoreCancelled = true)
        public void hopper(InventoryMoveItemEvent e) {
            var src = e.getSource();
            var dst = e.getDestination();
            if (InventoryOps.isSameChunk(src, dst)) return;
            HopperState state = new HopperState();
            if (!InventoryOps.forEachPosition(src, state::visitSource)) return;
            if (state.bad) {
                e.setCancelled(true);
                return;
            }
            InventoryOps.forEachPosition(dst, state::visitDest);
            if (state.hasDst && state.bad) e.setCancelled(true);
        }

        private final class HopperState {
            @Nullable World srcWorld;
            @Nullable Island island;
            boolean srcManaged;
            boolean hasDst;
            boolean bad;

            void visitSource(World w, int x, int z) {
                if (bad) return;
                if (srcWorld == null) {
                    srcWorld = w;
                    srcManaged = sky.skyWorlds.managed(w);
                    if (srcManaged) {
                        island = gate.active(x, z);
                        if (island == null) bad = true;
                    }
                } else if (srcManaged && !insideSource(w, x, z)) {
                    bad = true;
                }
            }

            void visitDest(World w, int x, int z) {
                hasDst = true;
                if (bad) return;
                if (!srcManaged) {
                    if (sky.skyWorlds.managed(w)) bad = true;
                } else if (!insideSource(w, x, z)) {
                    bad = true;
                }
            }

            private boolean insideSource(World w, int x, int z) {
                return w == srcWorld && island != null && island.area().contains(x, z);
            }
        }
    }

    static @Nullable Player player(@Nullable Entity entity) {
        if (entity instanceof Player p) return p;
        if (entity instanceof Projectile shot && shot.getShooter() instanceof Player p) return p;
        if (entity instanceof Tameable pet && pet.getOwner() instanceof Player p) return p;
        if (entity instanceof AreaEffectCloud cloud && cloud.getSource() instanceof Player p) return p;
        return null;
    }

    private @Nullable Island origin(Block block) { return gate.active(block.getX(), block.getZ()); }

    private boolean mark(Island island, World world, int x, int z) {
        if (!island.area().contains(x, z)) return false;
        sky.storage().journal().mark(island.id(), world, x, z);
        return true;
    }

    private boolean markSameOrContained(Island island, Block from, Block to) {
        int tx = to.getX(), tz = to.getZ();
        if (((from.getX() >> 4) != (tx >> 4) || (from.getZ() >> 4) != (tz >> 4))
                && !island.area().contains(tx, tz)) return false;
        sky.storage().journal().mark(island.id(), to.getWorld(), tx, tz);
        return true;
    }

    @EventHandler(ignoreCancelled = true)
    public void flow(BlockFromToEvent event) {
        Block from = event.getBlock();
        if (!sky.skyWorlds.managed(from.getWorld())) return;
        Island island = origin(from);
        if (island == null || !gate.rule(island, sky.flags.fluidFlag)
                || !markSameOrContained(island, from, event.getToBlock())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void spread(BlockSpreadEvent e) {
        Block to = e.getBlock();
        if (!sky.skyWorlds.managed(to.getWorld())) return;
        Block from = e.getSource();
        Island island = origin(from);
        if (island == null || !markSameOrContained(island, from, to)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void form(BlockFormEvent e) {
        if (e instanceof EntityBlockFormEvent) return;
        if (!gate.mark(e.getBlock())) e.setCancelled(true);
    }
    @EventHandler(ignoreCancelled = true) public void grow(BlockGrowEvent e) { if (!gate.mark(e.getBlock())) e.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void entityForm(EntityBlockFormEvent e) {
        Block block = e.getBlock();
        World w = block.getWorld();
        if (!sky.skyWorlds.managed(w)) return;
        Player actor = player(e.getEntity());
        if ((actor != null && !gate.allow(actor, w, block.getX(), block.getZ(), "place", true)) || !gate.mark(block)) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void fertilize(BlockFertilizeEvent e) {
        Block b = e.getBlock();
        World w = b.getWorld();
        if (!sky.skyWorlds.managed(w)) return;
        if (e.getPlayer() != null && !gate.allow(e.getPlayer(), w, b.getX(), b.getZ(), "place", true)) {
            e.setCancelled(true);
            return;
        }
        Island island = origin(b);
        if (island == null) {
            e.setCancelled(true);
            return;
        }
        long[] last = {Long.MIN_VALUE};
        e.getBlocks().removeIf(state -> !markDedup(island, w, state.getX(), state.getZ(), last));
    }

    @EventHandler(ignoreCancelled = true)
    public void tree(StructureGrowEvent e) {
        World w = e.getWorld();
        if (!sky.skyWorlds.managed(w)) return;
        Location loc = e.getLocation();
        Island island = gate.active(loc.getBlockX(), loc.getBlockZ());
        if (island == null) {
            e.setCancelled(true);
            return;
        }
        long[] last = {Long.MIN_VALUE};
        e.getBlocks().removeIf(state -> !markDedup(island, w, state.getX(), state.getZ(), last));
    }

    @EventHandler(ignoreCancelled = true) public void piston(BlockPistonExtendEvent e) { if (!pistonAllowed(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true); }
    @EventHandler(ignoreCancelled = true) public void retract(BlockPistonRetractEvent e) { if (!pistonAllowed(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true); }

    private boolean markDedup(Island island, World w, int x, int z, long[] last) {
        if (!island.area().contains(x, z)) return false;
        long key = PackedPos.packChunkFromBlock(x, z);
        if (last[0] != key) {
            last[0] = key;
            sky.storage().journal().mark(island.id(), w, x, z);
        }
        return true;
    }

    private boolean pistonAllowed(Block piston, List<Block> moved, BlockFace face) {
        World w = piston.getWorld();
        if (!sky.skyWorlds.managed(w)) return true;
        Island island = origin(piston);
        int dx = face.getModX(), dz = face.getModZ();
        long[] last = {Long.MIN_VALUE};
        if (island == null || !gate.rule(island, sky.flags.pistonsFlag)
                || !markDedup(island, w, piston.getX() + dx, piston.getZ() + dz, last)) return false;
        for (Block block : moved) {
            int bx = block.getX(), bz = block.getZ();
            if (!markDedup(island, w, bx, bz, last) || !markDedup(island, w, bx + dx, bz + dz, last)) return false;
        }
        return true;
    }

    @EventHandler(ignoreCancelled = true)
    public void ignite(BlockIgniteEvent e) {
        Block b = e.getBlock();
        if (e.getPlayer() != null) {
            if (!gate.allow(e.getPlayer(), b.getWorld(), b.getX(), b.getZ(), "place", true)) e.setCancelled(true);
        } else if (!natural(b, sky.flags.fireFlag)) e.setCancelled(true);
    }

    private boolean natural(Block block, IslandPermissions.@Nullable Flag flag) {
        World w = block.getWorld();
        if (!sky.skyWorlds.managed(w)) return true;
        Island island = origin(block);
        return island != null && gate.rule(island, flag) && mark(island, w, block.getX(), block.getZ());
    }

    @EventHandler(ignoreCancelled = true)
    public void burn(BlockBurnEvent e) {
        if (!natural(e.getBlock(), sky.flags.fireFlag)) e.setCancelled(true);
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
        if (w == null || !sky.skyWorlds.managed(w)) return;
        Island island = gate.active(ox, oz);
        if (island == null || !gate.rule(island, sky.flags.explosionFlag)) {
            blocks.clear();
            return;
        }
        long[] last = {Long.MIN_VALUE};
        blocks.removeIf(block -> !markDedup(island, w, block.getX(), block.getZ(), last));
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
        Island island = gate.active(first.getX(), first.getZ());
        for (var state : e.getBlocks()) {
            if (island == null || !mark(island, w, state.getX(), state.getZ())) {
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
        if (w == null || !sky.skyWorlds.managed(w)) return;
        Island island = gate.active(loc.getBlockX(), loc.getBlockZ());
        if (island == null || !gate.rule(island, sky.flags.spawnFlag)) {
            e.setCancelled(true);
            e.setShouldAbortSpawn(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void spawn(EntitySpawnEvent e) {
        Entity ent = e.getEntity();
        World w = ent.getWorld();
        if (!sky.skyWorlds.managed(w) || ent instanceof Player || sky.snapshots.restoring(ent)) return;
        int ex = NumberConversions.floor(ent.getX()), ez = NumberConversions.floor(ent.getZ());
        Island island = gate.active(ex, ez);
        if (!allowEntitySpawn(e, ent, island)) {
            e.setCancelled(true);
            return;
        }
        if (shouldDirtyEntity(ent)) sky.storage().journal().mark(island.id(), w, ex, ez);
    }

    private boolean allowEntitySpawn(EntitySpawnEvent e, Entity ent, @Nullable Island island) {
        if (island == null || ent instanceof EnderDragon) return false;
        if (e instanceof CreatureSpawnEvent cs && NATURAL_SPAWNS.contains(cs.getSpawnReason())) {
            return gate.rule(island, sky.flags.spawnFlag);
        }
        return true;
    }

    private static boolean shouldDirtyEntity(Entity ent) {
        return ent.isPersistent() && !(ent instanceof Item || ent instanceof Projectile || ent instanceof ExperienceOrb);
    }

    @EventHandler(ignoreCancelled = true)
    public void change(EntityChangeBlockEvent e) {
        Block block = e.getBlock();
        World w = block.getWorld();
        if (!sky.skyWorlds.managed(w)) return;
        Material type = block.getType();
        boolean farmland = type == Material.FARMLAND || type == Material.TURTLE_EGG;
        if (farmland && !gate.rule(w, block.getX(), block.getZ(), sky.flags.trampleFlag)) {
            e.setCancelled(true);
            return;
        }
        Player actor = player(e.getEntity());
        if (actor != null) {
            String key = farmland ? "farmland" : ProtectionGate.breakKey(type);
            if (!gate.allow(actor, w, block.getX(), block.getZ(), key, true)) e.setCancelled(true);
        } else if (!natural(block, sky.flags.mobGriefFlag)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent e) {
        Entity target = e.getEntity();
        World w = target.getWorld();
        if (!sky.skyWorlds.managed(w)) return;
        boolean blast = isBlast(e.getCause());
        Player victim = target instanceof Player p ? p : null;
        Player actor = attackerOf(e, target);
        if (!blast && victim == null && actor == null) return;
        int tx = NumberConversions.floor(target.getX()), tz = NumberConversions.floor(target.getZ());
        Island island = gate.active(tx, tz);
        if (isBlockedDamage(blast, victim, island)) {
            e.setCancelled(true);
            return;
        }
        if (actor != null && !allowAttack(actor, victim, target, w, tx, tz)) e.setCancelled(true);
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

    private boolean isBlockedDamage(boolean blast, @Nullable Player victim, @Nullable Island island) {
        if (blast && (island == null || !gate.rule(island, sky.flags.explosionDamageFlag))) return true;
        return victim != null && island != null && protectedVisitor(victim, island, sky.flags.visitorSafeFlag);
    }

    private boolean allowAttack(Player actor, @Nullable Player victim, Entity target, World w, int tx, int tz) {
        if (victim != null) return gate.pvp(actor, target);
        String key = target instanceof Hanging ? "entity_break" : "damage_entity";
        return gate.allow(actor, w, tx, tz, key, false);
    }

    private boolean protectedVisitor(Player p, Island island, IslandPermissions.@Nullable Flag flag) {
        IslandData data = sky.repo.cached(island.id());
        return data == null || (!data.members.containsKey(p.getUniqueId()) && !data.coop(p.getUniqueId()) && sky.flags.rule(data, flag));
    }

    @EventHandler
    public void death(PlayerDeathEvent e) {
        Player p = e.getPlayer();
        if (!sky.skyWorlds.managed(p.getWorld())) return;
        Island island = gate.active(NumberConversions.floor(p.getX()), NumberConversions.floor(p.getZ()));
        if (island == null || !protectedVisitor(p, island, sky.flags.visitorKeepFlag)) return;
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
            if (target.equals(actor)) continue;
            boolean allowed = target instanceof Player ? gate.pvp(actor, target)
                    : gate.allow(actor, target.getWorld(), NumberConversions.floor(target.getX()),
                            NumberConversions.floor(target.getZ()), "damage_entity", false);
            if (!allowed) e.setIntensity(target, 0);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void cloud(AreaEffectCloudApplyEvent e) {
        var cloud = e.getEntity();
        if (!sky.skyWorlds.managed(cloud.getWorld()) || !(cloud.getSource() instanceof Player actor)) return;
        var base = cloud.getBasePotionType();
        if (!harmful(cloud.getCustomEffects()) && (base == null || !harmful(base.getPotionEffects()))) return;
        e.getAffectedEntities().removeIf(entity -> !entity.equals(actor)
                && (entity instanceof Player ? !gate.pvp(actor, entity)
                : !gate.allow(actor, entity.getWorld(), NumberConversions.floor(entity.getX()),
                        NumberConversions.floor(entity.getZ()), "damage_entity", false)));
    }

    private static boolean harmful(Collection<PotionEffect> effects) {
        for (PotionEffect effect : effects) {
            if (effect.getType().getEffectCategory() == PotionEffectType.Category.HARMFUL) return true;
        }
        return false;
    }
}
