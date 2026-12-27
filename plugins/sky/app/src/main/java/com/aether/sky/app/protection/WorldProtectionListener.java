package com.aether.sky.app.protection;

import com.aether.sky.api.Island;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.permission.IslandPolicy;
import com.aether.sky.app.world.WorldDirectory.WorldEntry;
import com.destroystokyo.paper.event.entity.PreCreatureSpawnEvent;
import org.bukkit.Location;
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
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.util.NumberConversions;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;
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
        var fluid = enabled(dim, Key.FLUID);
        if (fluid == null) {
            event.setCancelled(true);
            return;
        }
        int x = from.getX(), z = from.getZ();
        var entry = gate.active(x, z);
        if (entry == null || !fluid.allows(entry.access(), dim.index()) || !containsFlow(entry.island().area(), event, x, z)) event.setCancelled(true);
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
        if (!gate.worlds.managed(to.getWorld())) return;
        Block from = e.getSource();
        var entry = gate.active(from.getX(), from.getZ());
        if (entry == null || !entry.island().area().contains(to.getX(), to.getZ())) e.setCancelled(true);
    }

    private boolean canForm(@Nullable Player actor, @Nullable Entry entry, WorldEntry dim) {
        if (actor == null) return entry != null && !entry.frozen();
        if (entry == null) return gate.deny(actor, null, null);
        var policy = entry.access().policy(dim.index());
        return gate.allow(actor, dim, entry, policy.classifier().fixed(Key.PLACE), true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityBlockForm(EntityBlockFormEvent e) {
        Block block = e.getBlock();
        var dim = gate.worlds.find(block.getWorld());
        if (dim == null) return;
        if (!canForm(IslandProtection.responsiblePlayer(e.getEntity()), gate.entry(block.getX(), block.getZ()), dim)) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockFertilize(BlockFertilizeEvent e) {
        Block b = e.getBlock();
        var dim = gate.worlds.find(b.getWorld());
        if (dim == null) return;
        var entry = gate.entry(b.getX(), b.getZ());
        if (!canForm(e.getPlayer(), entry, dim)) {
            e.setCancelled(true);
            return;
        }
        var area = entry.island().area();
        e.getBlocks().removeIf(state -> !area.contains(state.getX(), state.getZ()));
    }

    @EventHandler(ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent e) {
        World w = e.getWorld();
        if (!gate.worlds.managed(w)) return;
        Location loc = e.getLocation();
        int ox = loc.getBlockX(), oz = loc.getBlockZ();
        var entry = gate.active(ox, oz);
        if (entry == null) {
            e.setCancelled(true);
            return;
        }
        var area = entry.island().area();
        e.getBlocks().removeIf(state -> !area.contains(state.getX(), state.getZ()));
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
        var entry = gate.active(x, z);
        if (entry == null || !pistons.allows(entry.access(), dim.index())) return false;
        return containsPush(entry.island().area(), x, z, moved, face);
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
        } else if (!fire(b)) e.setCancelled(true);
    }

    private boolean fire(Block block) {
        var dim = gate.worlds.find(block.getWorld());
        if (dim == null) return true;
        var entry = gate.active(block.getX(), block.getZ());
        return entry != null && rule(entry, dim, Key.FIRE);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent e) {
        if (!fire(e.getBlock())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        Location o = e.getLocation();
        explosion(o.getWorld(), o.getBlockX(), o.getBlockZ(), e.blockList());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        Block b = e.getBlock();
        explosion(b.getWorld(), b.getX(), b.getZ(), e.blockList());
    }

    private void explosion(@Nullable World w, int ox, int oz, List<Block> blocks) {
        var dim = gate.worlds.find(w);
        if (dim == null) return;
        var entry = gate.active(ox, oz);
        if (entry == null || !rule(entry, dim, Key.EXPLOSION)) {
            blocks.clear();
            return;
        }
        var area = entry.island().area();
        blocks.removeIf(block -> !area.contains(block.getX(), block.getZ()));
    }

    @EventHandler(ignoreCancelled = true)
    public void onPortalCreate(PortalCreateEvent e) {
        World w = e.getWorld();
        if (!gate.worlds.managed(w)) return;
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
        var area = entry.island().area();
        for (var state : e.getBlocks()) {
            if (!area.contains(state.getX(), state.getZ())) {
                e.setCancelled(true);
                return;
            }
        }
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
        if (entry == null || !spawn.allows(entry.access(), dim.index())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntitySpawn(EntitySpawnEvent e) {
        Entity ent = e.getEntity();
        var dim = gate.worlds.find(ent.getWorld());
        if (dim == null || ent instanceof Player || restoring.test(ent)) return;
        var entry = gate.active(NumberConversions.floor(ent.getX()), NumberConversions.floor(ent.getZ()));
        if (entry == null || ent instanceof EnderDragon
                || (e instanceof CreatureSpawnEvent cs && NATURAL_SPAWNS.contains(cs.getSpawnReason())
                && !rule(entry, dim, Key.SPAWN))) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent e) {
        Block block = e.getBlock();
        var dim = gate.worlds.find(block.getWorld());
        if (dim == null) return;
        var entry = gate.entry(block.getX(), block.getZ());
        Player actor = IslandProtection.responsiblePlayer(e.getEntity());
        if (entry == null || entry.frozen()) {
            e.setCancelled(true);
            if (actor != null) gate.deny(actor, entry, null);
            return;
        }
        if (!canChange(actor, entry, dim, block)) e.setCancelled(true);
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
}
