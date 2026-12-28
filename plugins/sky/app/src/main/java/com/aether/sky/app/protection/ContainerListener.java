package com.aether.sky.app.protection;

import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.engine.item.InventoryOps;
import com.aether.sky.app.permission.ActionTargetClassifier.Match;
import com.aether.sky.app.permission.IslandGridDirectory.Entry;
import com.aether.sky.app.permission.IslandPolicy;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import org.bukkit.World;
import org.bukkit.block.BlockState;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryInteractEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.jspecify.annotations.Nullable;

final class ContainerListener implements Listener {
    private final IslandProtection gate;

    ContainerListener(IslandProtection gate) { this.gate = gate; }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent e) {
        inventory(e);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent e) {
        inventory(e);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent e) {
        if (e.getPlayer() instanceof Player p) checkInventory(e, p, e.getInventory());
    }

    private void inventory(InventoryInteractEvent e) {
        if (e.getWhoClicked() instanceof Player player) checkInventory(e, player, e.getView().getTopInventory());
    }

    private void checkInventory(Cancellable e, Player player, Inventory inventory) {
        var holder = inventory.getHolder(false);
        if (!(holder instanceof BlockState || holder instanceof DoubleChest || holder instanceof Entity && !(holder instanceof Player))) return;
        InventoryOps.forEachPosition(inventory, new ContainerCheck(e, player, holder));
    }

    private final class ContainerCheck implements InventoryOps.BlockPosConsumer {
        private final Cancellable event;
        private final Player player;
        private final InventoryHolder holder;
        private @Nullable World checkedWorld;
        private @Nullable Entry checked;
        private @Nullable IslandPolicy bound;
        private @Nullable Match container;

        ContainerCheck(Cancellable event, Player player, InventoryHolder holder) {
            this.event = event;
            this.player = player;
            this.holder = holder;
        }

        private boolean alreadyChecked(World world, int x, int z) {
            return world == checkedWorld && checked != null && checked.island().area().contains(x, z);
        }

        @Override
        public void accept(World world, int x, int z) {
            if (event.isCancelled()) return;
            if (alreadyChecked(world, x, z)) return;
            var dim = gate.worlds.find(world);
            if (dim == null) return;
            var entry = gate.entry(x, z);
            if (entry == null && gate.outside(player, dim, x, z, Key.CONTAINER)) return;
            if (entry == null || entry.frozen()) {
                event.setCancelled(true);
                gate.deny(player, entry, null);
                return;
            }
            var policy = entry.access().policy(dim.index());
            var rights = entry.access().permissions(player.getUniqueId());
            if (policy.classifier().unrestricted(rights, dim.index(), ActionSlot.OPEN_CONTAINER)) return;
            if (policy != bound) {
                bound = policy;
                container = policy.classifier().classifyContainer(holder);
            }
            if (!gate.check(player, dim, entry, rights, container, true)) {
                event.setCancelled(true);
                return;
            }
            checkedWorld = world;
            checked = entry;
        }
    }
}
