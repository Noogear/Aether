package com.aether.sky.app.protection;

import com.aether.sky.api.Island;
import com.aether.engine.item.BlockRegistry;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.permission.IslandPolicy;
import com.aether.sky.app.world.WorldDirectory.WorldEntry;
import com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.FallingBlock;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.raid.RaidTriggerEvent;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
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
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

final class WorldProtectionListener implements Listener {
    private static final Set<SpawnReason> NATURAL_SPAWNS = Set.of(
            SpawnReason.NATURAL, SpawnReason.JOCKEY, SpawnReason.PATROL, SpawnReason.RAID,
            SpawnReason.REINFORCEMENTS, SpawnReason.DEFAULT, SpawnReason.LIGHTNING
    );

    private final IslandProtection gate;
    private final Predicate<Entity> restoring;

    WorldProtectionListener(IslandProtection gate, Predicate<Entity> restoring) {
        this.gate = gate;
        this.restoring = restoring;
    }

    private boolean rule(Entry entry, WorldEntry dim, Key action) {
        return entry.access().policy(dim.index()).rule(action).allows(entry.access(), dim.index());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockFromTo(BlockFromToEvent event) {
        Block from = event.getBlock();
        var dim = gate.worlds.find(from.getWorld());
        if (dim == null) return;
        int x = from.getX(), z = from.getZ();
        var action = flowRule(from.getType());
        if (action == null) {
            if (!eggMove(dim, event, x, z)) event.setCancelled(true);
            return;
        }
        var fluid = enabled(dim, action);
        if (fluid == null) {
            event.setCancelled(true);
            return;
        }
        var entry = gate.active(x, z);
        if (entry == null && outside(dim, x, z, action)) {
            var target = event.getToBlock();
            if (!outside(dim, target.getX(), target.getZ(), action)) event.setCancelled(true);
            return;
        }
        if (entry == null || !fluid.allows(entry.access(), dim.index()) || !containsFlow(entry.island().area(), event, x, z)) event.setCancelled(true);
    }

    private boolean eggMove(WorldEntry dim, BlockFromToEvent event, int x, int z) {
        var origin = gate.active(x, z);
        if (origin != null) return containsFlow(origin.island().area(), event, x, z);
        var target = event.getToBlock();
        return outside(dim, x, z, Key.DRAGON_EGG) && outside(dim, target.getX(), target.getZ(), Key.DRAGON_EGG);
    }

    static @Nullable Key flowRule(Material source) {
        if (source == Material.DRAGON_EGG) return null;
        return source == Material.LAVA ? Key.LAVA_FLOW : Key.WATER_FLOW;
    }

    private IslandPolicy.@Nullable Rule enabled(WorldEntry dim, Key key) {
        if (!gate.sky.ready()) return null;
        var rule = gate.flags.policy(dim.index()).rule(key);
        return rule.forced() == com.aether.sky.domain.TriStateBitSet.Value.DENY ? null : rule;
    }

    static boolean containsFlow(com.aether.sky.api.Island.Area area, BlockFromToEvent event, int x, int z) {
        var face = event.getFace();
        if (face != BlockFace.SELF) return area.contains(x + face.getModX(), z + face.getModZ());
        // Explicit destinations (including dragon eggs) have no directional offset.
        Block to = event.getToBlock();
        return area.contains(to.getX(), to.getZ());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockSpread(BlockSpreadEvent e) {
        Block to = e.getBlock();
        var dim = gate.worlds.find(to.getWorld());
        if (dim == null) return;
        Block from = e.getSource();
        var entry = gate.active(from.getX(), from.getZ());
        var type = e.getNewState().getType();
        boolean fire = type == Material.FIRE || type == Material.SOUL_FIRE;
        if (entry == null && fire && outside(dim, from.getX(), from.getZ(), Key.FIRE)
                && outside(dim, to.getX(), to.getZ(), Key.FIRE)) return;
        if (entry == null || !entry.island().area().contains(to.getX(), to.getZ())
                || fire && !rule(entry, dim, Key.FIRE)) e.setCancelled(true);
    }

    private boolean canForm(@Nullable Player actor, @Nullable Entry entry, WorldEntry dim, int x, int z) {
        if (entry == null) return gate.outside(actor, dim, x, z, Key.PLACE) || actor != null && gate.deny(actor, null, null);
        if (actor == null) return !entry.frozen();
        var policy = entry.access().policy(dim.index());
        return gate.allow(actor, dim, entry, policy.classifier().fixed(Key.PLACE), true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityBlockForm(EntityBlockFormEvent e) {
        Block block = e.getBlock();
        var dim = gate.worlds.find(block.getWorld());
        if (dim == null) return;
        var actor = IslandProtection.responsiblePlayer(e.getEntity());
        int x = block.getX(), z = block.getZ();
        boolean allowed = actor == null ? gate.ruleAt(dim, x, z, Key.MOB_GRIEF) : gate.allow(actor, dim.world(), x, z, Key.PLACE);
        if (!allowed || frozenWater(e.getNewState().getType()) && !gate.ruleAt(dim, x, z, Key.ICE_SNOW_FORM)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockFertilize(BlockFertilizeEvent e) {
        Block b = e.getBlock();
        var dim = gate.worlds.find(b.getWorld());
        if (dim == null) return;
        if (!growth(e.getPlayer(), dim, b.getX(), b.getZ(), e.getBlocks())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent e) {
        var dim = gate.worlds.find(e.getWorld());
        if (dim == null) return;
        Location loc = e.getLocation();
        if (!growth(e.getPlayer(), dim, loc.getBlockX(), loc.getBlockZ(), e.getBlocks())) e.setCancelled(true);
    }

    private boolean growth(@Nullable Player actor, WorldEntry dim, int x, int z, List<org.bukkit.block.BlockState> blocks) {
        var entry = gate.entry(x, z);
        if (!canForm(actor, entry, dim, x, z)) return false;
        if (entry == null) {
            blocks.removeIf(state -> state.getWorld() != dim.world()
                    || !gate.outsideOnly(actor, dim, state.getX(), state.getZ(), Key.PLACE));
        } else {
            var area = entry.island().area();
            blocks.removeIf(state -> state.getWorld() != dim.world() || !area.contains(state.getX(), state.getZ()));
        }
        return true;
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockPistonExtend(BlockPistonExtendEvent e) {
        if (!pistonAllowed(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockPistonRetract(BlockPistonRetractEvent e) {
        if (!pistonAllowed(e.getBlock(), e.getBlocks(), e.getDirection())) e.setCancelled(true);
    }

    private boolean pistonAllowed(Block piston, List<Block> moved, BlockFace face) {
        var dim = gate.worlds.find(piston.getWorld());
        if (dim == null) return true;
        var pistons = enabled(dim, Key.PISTONS);
        if (pistons == null) return false;
        int x = piston.getX(), z = piston.getZ();
        var entry = gate.entry(x, z);
        if (entry == null) return outsidePush(dim, x, z, moved, face);
        if (entry.frozen() || !pistons.allows(entry.access(), dim.index())) return false;
        return containsPush(entry.island().area(), x, z, moved, face);
    }

    private boolean outsidePush(WorldEntry dim, int x, int z, List<Block> moved, BlockFace face) {
        int dx = face.getModX(), dz = face.getModZ();
        if (!gate.outside(null, dim, x, z, Key.PISTONS) || !outside(dim, x + dx, z + dz, Key.PISTONS)) return false;
        for (Block block : moved) {
            if (!outside(dim, block.getX(), block.getZ(), Key.PISTONS)
                    || !outside(dim, block.getX() + dx, block.getZ() + dz, Key.PISTONS)) return false;
        }
        return true;
    }

    static boolean containsPush(Island.Area area, int x, int z, List<Block> moved, BlockFace face) {
        int dx = face.getModX(), dz = face.getModZ();
        if (!area.contains(x + dx, z + dz)) return false;
        // A source and its destination must both fit in the island.
        int left = area.minX() - Math.min(dx, 0), top = area.minZ() - Math.min(dz, 0);
        int width = area.diameter() - Math.abs(dx), depth = area.diameter() - Math.abs(dz);
        for (Block block : moved) {
            if (Integer.compareUnsigned(block.getX() - left, width) >= 0
                    || Integer.compareUnsigned(block.getZ() - top, depth) >= 0) return false;
        }
        return true;
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockIgnite(BlockIgniteEvent e) {
        Block b = e.getBlock();
        if (e.getPlayer() != null) {
            if (!gate.allow(e.getPlayer(), b.getWorld(), b.getX(), b.getZ(), Key.PLACE)) e.setCancelled(true);
        } else if (!environment(b, Key.FIRE)) e.setCancelled(true);
    }

    private boolean outside(WorldEntry dim, int x, int z, Key action) {
        return gate.outsideOnly(null, dim, x, z, action);
    }

    private boolean environment(Block block, Key key) {
        var dim = gate.worlds.find(block.getWorld());
        if (dim == null) return true;
        return gate.ruleAt(dim, block.getX(), block.getZ(), key);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent e) {
        if (!environment(e.getBlock(), Key.FIRE)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        Location o = e.getLocation();
        explosion(o.getWorld(), o.getBlockX(), o.getBlockZ(), e.getEntity(), e.blockList());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        Block b = e.getBlock();
        explosion(b.getWorld(), b.getX(), b.getZ(), null, e.blockList());
    }

    private void explosion(@Nullable World w, int ox, int oz, @Nullable Entity source, List<Block> blocks) {
        var dim = gate.worlds.find(w);
        if (dim == null || blocks.isEmpty()) return;
        var entry = gate.entry(ox, oz);
        if (source != null && !gate.sameOrigin(dim, entry, source.getOrigin(), Key.EXPLOSION)) {
            blocks.clear();
            return;
        }
        var actor = IslandProtection.responsiblePlayer(source);
        if (entry == null) {
            if (gate.outside(null, dim, ox, oz, Key.EXPLOSION)) outsideExplosion(dim, blocks, actor);
            else blocks.clear();
            return;
        }
        if (entry.frozen() || !rule(entry, dim, Key.EXPLOSION)) {
            blocks.clear();
            return;
        }
        islandExplosion(dim.world(), dim.index(), entry, blocks, actor == null ? null : actor.getUniqueId(),
                actor != null && gate.bypass.test(actor), gate.blocks);
    }

    private void outsideExplosion(WorldEntry dim, List<Block> blocks, @Nullable Player actor) {
        blocks.removeIf(block -> block.getWorld() != dim.world() || !outside(dim, block.getX(), block.getZ(), Key.EXPLOSION)
                || actor != null && !gate.outside(actor, dim, block.getX(), block.getZ(), Key.BREAK));
    }

    static void islandExplosion(World world, int index, Entry entry, List<Block> blocks, @Nullable UUID actor,
                                boolean bypass, BlockRegistry registry) {
        var area = entry.island().area();
        var classifier = entry.access().policy(index).classifier();
        var rights = actor == null ? null : entry.access().permissions(actor);
        boolean free = actor == null || classifier.unrestricted(rights, index, ActionSlot.BREAK);
        blocks.removeIf(block -> {
            if (block.getWorld() != world || !area.contains(block.getX(), block.getZ())) return true;
            if (free) return false;
            var action = classifier.classifyBreak(block.getType(), classifier.customBreak() ? registry.identify(block) : null);
            var denied = IslandProtection.denied(entry, index, rights, action);
            return denied != null && (denied.rule() || !bypass);
        });
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onPreCreatureSpawn(PreCreatureSpawnEvent e) {
        if (!NATURAL_SPAWNS.contains(e.getReason())) return;
        Location loc = e.getSpawnLocation();
        World w = loc.getWorld();
        var dim = gate.worlds.find(w);
        if (dim == null) return;
        if (!gate.sky.ready()) {
            e.setCancelled(true);
            return;
        }
        var spawn = gate.flags.policy(dim.index()).rule(Key.SPAWN);
        if (spawn.forced() == com.aether.sky.domain.TriStateBitSet.Value.DENY) {
            e.setCancelled(true);
            e.setShouldAbortSpawn(true);
            return;
        }
        var entry = gate.active(loc.getBlockX(), loc.getBlockZ());
        if (entry == null ? !outside(dim, loc.getBlockX(), loc.getBlockZ(), Key.SPAWN) : !spawn.allows(entry.access(), dim.index())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntitySpawn(EntitySpawnEvent e) {
        Entity ent = e.getEntity();
        var dim = gate.worlds.find(ent.getWorld());
        if (dim == null || ent instanceof Player || restoring.test(ent)) return;
        int x = NumberConversions.floor(ent.getX()), z = NumberConversions.floor(ent.getZ());
        var entry = gate.entry(x, z);
        if (entry == null) {
            if (!outsideSpawn(ent, dim, x, z)) e.setCancelled(true);
            return;
        }
        if (entry.frozen() || ent instanceof EnderDragon || (e instanceof CreatureSpawnEvent cs && NATURAL_SPAWNS.contains(cs.getSpawnReason())
                && !rule(entry, dim, Key.SPAWN))) e.setCancelled(true);
    }

    private boolean outsideSpawn(Entity entity, WorldEntry dim, int x, int z) {
        if (entity instanceof EnderDragon) return false;
        if (entity instanceof org.bukkit.entity.Projectile shot && shot.getShooter() instanceof Player player) {
            var key = switch (shot) {
                case org.bukkit.entity.FishHook ignored -> Key.FISH;
                case org.bukkit.entity.ThrownExpBottle ignored -> Key.EXP_BOTTLE;
                case org.bukkit.entity.EnderPearl ignored -> Key.ENDER_PEARL;
                default -> Key.PROJECTILE_THROW;
            };
            return gate.outside(player, dim, x, z, key);
        }
        return gate.outside(null, dim, x, z, Key.SPAWN);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent e) {
        Block block = e.getBlock();
        var dim = gate.worlds.find(block.getWorld());
        if (dim == null) return;
        var entry = gate.entry(block.getX(), block.getZ());
        Player actor = IslandProtection.responsiblePlayer(e.getEntity());
        if (entry == null) {
            if (!outsideChange(actor, e, dim, block)) e.setCancelled(true);
            return;
        }
        if (entry.frozen()) {
            e.setCancelled(true);
            if (actor != null) gate.deny(actor, entry, null);
            return;
        }
        if (e.getEntity() instanceof FallingBlock falling) {
            if (e.getTo() != Material.AIR) {
                var origin = falling.getOrigin();
                if (origin == null || origin.getWorld() != block.getWorld()
                        || !entry.island().area().contains(origin.getBlockX(), origin.getBlockZ())) e.setCancelled(true);
            }
            return;
        }
        if (!canChange(actor, entry, dim, block)) e.setCancelled(true);
    }

    private boolean outsideChange(@Nullable Player actor, EntityChangeBlockEvent event, WorldEntry dim, Block block) {
        if (event.getEntity() instanceof FallingBlock falling) {
            return gate.outside(null, dim, block.getX(), block.getZ(), Key.PLACE)
                    && (event.getTo() == Material.AIR || gate.sameOrigin(dim, null, falling.getOrigin(), Key.PLACE));
        }
        if (actor == null) return gate.outside(null, dim, block.getX(), block.getZ(), Key.MOB_GRIEF);
        return gate.outside(actor, dim, block.getX(), block.getZ(), Key.BREAK) || gate.deny(actor, null, null);
    }

    private boolean canChange(@Nullable Player actor, Entry entry, WorldEntry dim, Block block) {
        var policy = entry.access().policy(dim.index());
        if (actor == null && !policy.rule(Key.MOB_GRIEF).allows(entry.access(), dim.index())) return false;
        var c = policy.classifier();
        var type = block.getType();
        String id = c.customPhysical() || actor != null && c.customBreak() ? gate.blocks.identify(block) : null;
        var physical = c.classifyPhysical(type, id);
        if (actor == null) return physical.rule() == null || policy.rule(physical.rule()).allows(entry.access(), dim.index());
        var pair = physical.rule() != null ? physical : c.classifyBreak(type, id);
        return gate.allow(actor, dim, entry, pair, true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onLeavesDecay(LeavesDecayEvent e) {
        if (!environment(e.getBlock(), Key.LEAF_DECAY)) e.setCancelled(true);
    }

    static boolean frozenWater(Material type) {
        return switch (type) {
            case ICE, FROSTED_ICE, SNOW, SNOW_BLOCK, POWDER_SNOW -> true;
            default -> false;
        };
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockForm(BlockFormEvent e) {
        if (e instanceof EntityBlockFormEvent) return;
        if (frozenWater(e.getNewState().getType()) && !environment(e.getBlock(), Key.ICE_SNOW_FORM)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent e) {
        if (frozenWater(e.getBlock().getType()) && !environment(e.getBlock(), Key.ICE_SNOW_MELT)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onRaidTrigger(RaidTriggerEvent e) {
        var dim = gate.worlds.find(e.getWorld());
        if (dim == null) return;
        var center = e.getRaid().getLocation();
        if (!gate.ruleAt(dim, center.getBlockX(), center.getBlockZ(), Key.RAID_TRIGGER)) e.setCancelled(true);
    }
}
