package com.aether.gameplay.managedblock;

import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.WorldLoadEvent;
import com.aether.gameplay.common.EventProbe;

import java.util.List;

/**
 * Package-private Bukkit event guard lazily registered by {@link ManagedBlockService}
 * so event handler methods stay off the public service API.
 */
final class ManagedBlockListener implements Listener {

    private final ManagedBlockService service;

    private final ContainerBindings containers;

    ManagedBlockListener(ManagedBlockService service) {
        this.service = service;
        this.containers = service.containers;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void load(org.bukkit.event.world.ChunkLoadEvent event) {
        containers.load(event.getChunk());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void click(org.bukkit.event.player.PlayerInteractEvent event) {
        if (EventProbe.active()) return;
        var block = event.getClickedBlock();
        if (block == null || service.isEmpty() || !event.getAction().isRightClick()) return;
        var control = containers.at(block);
        if (control == null) return;
        if (control.expansion() != null && event.getPlayer().isSneaking() && event.getItem() != null
                && event.getItem().getType() == block.getType()) {
            return;
        }
        event.setCancelled(true);
        if (event.getHand() == org.bukkit.inventory.EquipmentSlot.HAND) control.open(event.getPlayer(), block);
    }

    private final class ContainerCheck implements com.aether.engine.item.InventoryOps.BlockPos3DConsumer {
        private boolean managed;
        @Override public void accept(org.bukkit.World world, int x, int y, int z) {
            if (!managed) managed = service.isManagedContainer(world.getUID(), x, y, z);
        }
        boolean applies(org.bukkit.inventory.Inventory inventory) {
            com.aether.engine.item.InventoryOps.forEachBlockPosition(inventory, this);
            return managed;
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void open(org.bukkit.event.inventory.InventoryOpenEvent event) {
        if (!service.isEmpty() && new ContainerCheck().applies(event.getInventory())
                && !com.aether.engine.item.NativeContainers.trustedView(event.getInventory())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void place(org.bukkit.event.block.BlockPlaceEvent event) {
        pair(event, false);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void placed(org.bukkit.event.block.BlockPlaceEvent event) {
        if (event.canBuild()) pair(event, true);
    }

    private void pair(org.bukkit.event.block.BlockPlaceEvent event, boolean confirmed) {
        if (service.isEmpty() || EventProbe.active()) return;
        var block = event.getBlockPlaced();
        var face = com.aether.engine.item.InventoryOps.chestPartner(block);
        if (face == null) return;
        var world = block.getWorld();
        int x = block.getX() + face.getModX(), z = block.getZ() + face.getModZ();
        if (!service.isManagedContainer(world.getUID(), x, block.getY(), z)) return;
        var anchor = world.getBlockAt(x, block.getY(), z);
        var control = containers.at(anchor);
        var expansion = control == null ? null : control.expansion();
        if (!confirmed) {
            if (expansion == null || !expansion.permits(event.getPlayer(), block)) event.setCancelled(true);
        } else if (expansion != null) {
            com.aether.engine.item.NativeContainers.whenJoined(anchor, block, control.automation(), () -> expansion.joined(block));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (!service.isEmpty() && !service.allowPlayerBreak(event.getPlayer(), event.getBlock())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (!service.isEmpty()) event.blockList().removeIf(service::isProtectedBlock);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (!service.isEmpty()) event.blockList().removeIf(service::isProtectedBlock);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (!service.isEmpty() && containsProtected(event.getBlocks())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!service.isEmpty() && containsProtected(event.getBlocks())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        if (!service.isEmpty() && service.isProtectedBlock(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockFade(BlockFadeEvent event) {
        if (!service.isEmpty() && service.isProtectedBlock(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockFromTo(BlockFromToEvent event) {
        if (!service.isEmpty() && service.isProtectedBlock(event.getToBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldLoad(WorldLoadEvent event) {
        service.recoverWorld(event.getWorld());
    }

    private boolean containsProtected(List<Block> blocks) {
        for (int i = 0, n = blocks.size(); i < n; i++) {
            if (service.isProtectedBlock(blocks.get(i))) return true;
        }
        return false;
    }
}
