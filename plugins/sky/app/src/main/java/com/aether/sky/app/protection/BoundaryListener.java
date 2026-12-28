package com.aether.sky.app.protection;

import com.aether.sky.api.Island.Area;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import io.papermc.paper.event.entity.EntityConstructEvent;
import io.papermc.paper.event.world.StructuresLocateEvent;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.type.Chest;
import org.bukkit.block.data.type.Crafter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.world.AsyncStructureSpawnEvent;
import org.bukkit.event.world.PortalCreateEvent;
import org.bukkit.util.NumberConversions;

/** Checks physical transfers that must stay inside a single active island. */
final class BoundaryListener implements Listener {
    private final IslandProtection gate;

    BoundaryListener(IslandProtection gate) { this.gate = gate; }

    static boolean contained(Area area, Block block) {
        int x = block.getX(), z = block.getZ();
        if (x != area.minX() && x != area.maxX() && z != area.minZ() && z != area.maxZ()) return true;
        return switch (block.getType()) {
            case DISPENSER, DROPPER, HOPPER, CRAFTER, CHEST, TRAPPED_CHEST -> {
                var face = output(block.getBlockData());
                yield area.contains(x + face.getModX(), z + face.getModZ());
            }
            default -> true;
        };
    }

    static BlockFace output(BlockData data) {
        if (data instanceof Chest chest) {
            BlockFace face = chest.getFacing();
            return switch (chest.getType()) {
                case SINGLE -> BlockFace.SELF;
                case LEFT -> clockwise(face);
                case RIGHT -> clockwise(face).getOppositeFace();
            };
        }
        if (data instanceof Crafter crafter) {
            return switch (crafter.getOrientation()) {
                case NORTH_UP -> BlockFace.NORTH;
                case SOUTH_UP -> BlockFace.SOUTH;
                case EAST_UP -> BlockFace.EAST;
                case WEST_UP -> BlockFace.WEST;
                default -> BlockFace.SELF;
            };
        }
        return ((Directional) data).getFacing();
    }

    private static BlockFace clockwise(BlockFace face) {
        return switch (face) {
            case NORTH -> BlockFace.EAST;
            case SOUTH -> BlockFace.WEST;
            case EAST -> BlockFace.SOUTH;
            case WEST -> BlockFace.NORTH;
            default -> throw new IllegalArgumentException(face.name());
        };
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onDispense(BlockDispenseEvent e) {
        Block block = e.getBlock();
        if (!gate.worlds.managed(block.getWorld())) return;
        var entry = gate.active(block.getX(), block.getZ());
        if (entry == null || !contained(entry.island().area(), block)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onConstruct(EntityConstructEvent e) {
        var entity = e.getEntity();
        var world = entity.getWorld();
        if (!gate.worlds.managed(world)) return;
        var entry = gate.active(NumberConversions.floor(entity.getX()), NumberConversions.floor(entity.getZ()));
        if (entry == null) {
            e.setCancelled(true);
            return;
        }
        var area = entry.island().area();
        for (var block : e.getBlocks()) {
            if (block.getWorld() != world || !area.contains(block.getX(), block.getZ())) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPortalCreate(PortalCreateEvent e) {
        var dim = gate.worlds.find(e.getWorld());
        if (dim == null) return;
        if (e.getReason() != PortalCreateEvent.CreateReason.FIRE) {
            e.setCancelled(true);
            return;
        }
        if (e.getBlocks().isEmpty()) return;
        var first = e.getBlocks().getFirst();
        var entry = gate.entry(first.getX(), first.getZ());
        var actor = IslandProtection.responsiblePlayer(e.getEntity());
        if (entry != null && entry.frozen()) {
            e.setCancelled(true);
            return;
        }
        for (var state : e.getBlocks()) {
            boolean inside = entry == null ? gate.outsideOnly(actor, dim, state.getX(), state.getZ(), Key.PORTAL)
                    : entry.island().area().contains(state.getX(), state.getZ());
            if (!inside || state.getWorld() != dim.world()) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPortal(EntityPortalEvent e) {
        if (e.getEntity() instanceof Player) return;
        var to = e.getTo();
        if (gate.worlds.managed(e.getFrom().getWorld()) || to != null && gate.worlds.managed(to.getWorld())) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onStructure(AsyncStructureSpawnEvent e) {
        if (gate.worlds.managed(e.getWorld())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onLocate(StructuresLocateEvent e) {
        if (gate.worlds.managed(e.getWorld())) e.setCancelled(true);
    }
}
