package com.aether.engine.ui.menu;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.InventoryOps;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.ui.inventory.SharedVirtualInventory;
import com.aether.engine.ui.inventory.SharedVirtualInventory.SlotClickKind;
import com.aether.engine.ui.inventory.SharedVirtualInventory.SlotClickResult;
import com.aether.engine.ui.inventory.VirtualInventoryViewer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Package-private bridge connecting a {@link NativeContainerMenu} to one or more decoupled
 * {@link SharedVirtualInventory} regions exclusively via {@link VirtualInventoryViewer} and
 * {@link SharedVirtualInventory}'s public Bukkit-level atomic operations.
 */
final class NativeSharedBridge {

    private final @Nullable BindingViewer[] slotBindings;
    private final List<BindingViewer> bindings = new ArrayList<>(0);
    private final boolean active;

    NativeSharedBridge(
            NativeContainerMenu menu,
            SimpleContainer topContainer,
            int topSize,
            List<MenuScreenConfig.SharedBinding> specs
    ) {
        this.slotBindings = new BindingViewer[topSize];
        if (specs.isEmpty()) {
            this.active = false;
            return;
        }
        AetherScheduler scheduler = menu.resolveScheduler();
        for (int i = 0, n = specs.size(); i < n; i++) {
            MenuScreenConfig.SharedBinding spec = specs.get(i);
            BindingViewer binding = new BindingViewer(
                    menu, scheduler, spec.inventory(),
                    spec.menuSlotOffset(), spec.virtualOffset(), spec.length()
            );
            binding.registration = spec.inventory().addViewer(binding);
            org.bukkit.inventory.@Nullable ItemStack[] initial =
                    spec.inventory().snapshotSlice(spec.virtualOffset(), spec.length());
            bindings.add(binding);
            for (int k = 0; k < spec.length(); k++) {
                int s = spec.menuSlotOffset() + k;
                slotBindings[s] = binding;
                topContainer.setItem(s, toNms(initial[k]));
            }
        }
        this.active = true;
    }

    boolean isActive() { return active; }
    boolean isSharedSlot(int slot) { return slot >= 0 && slot < slotBindings.length && slotBindings[slot] != null; }

    void detachAll() {
        for (int i = 0, n = bindings.size(); i < n; i++) {
            Registration reg = bindings.get(i).registration;
            if (reg != null) reg.close();
        }
    }

    void handleClick(
            NativeContainerMenu menu, SimpleContainer topContainer,
            int slotId, int button, ContainerInput input
    ) {
        BindingViewer binding = slotBindings[slotId];
        if (binding == null) return;
        int virtualSlot = binding.virtualOffset + (slotId - binding.menuSlotOffset);
        Player viewer = menu.viewer();
        if (input == ContainerInput.QUICK_MOVE) {
            org.bukkit.inventory.ItemStack taken = binding.inventory.takeSlot(virtualSlot, binding);
            if (taken != null && !taken.isEmpty()) {
                topContainer.setItem(slotId, ItemStack.EMPTY);
                int rem = InventoryOps.insertAmount(viewer.getInventory(), taken, taken.getAmount());
                if (rem > 0) {
                    int unreturned = binding.inventory.insertAmountIntoSlice(
                            binding.virtualOffset, binding.length, taken, rem, null
                    );
                    if (unreturned > 0) InventoryOps.insertOrDrop(viewer, taken, unreturned);
                }
                menu.broadcastChanges();
            }
            return;
        }
        SlotClickKind kind = mapClickKind(button, input);
        if (kind == null) return;
        SlotClickResult res = binding.inventory.applySlotClick(virtualSlot, toBukkitOrNull(menu.getCarried()), kind, binding);
        if (res.changed()) {
            topContainer.setItem(slotId, toNms(res.newSlotItem()));
            menu.setCarried(toNms(res.newCarried()));
            if (res.droppedItem() != null && !res.droppedItem().isEmpty()) {
                viewer.getWorld().dropItemNaturally(viewer.getLocation(), res.droppedItem());
            }
        }
    }

    ItemStack shiftFromPlayerSlot(NativeContainerMenu menu, Slot slot) {
        if (!slot.hasItem()) return ItemStack.EMPTY;
        ItemStack src = slot.getItem();
        int orig = src.getCount();
        int remaining = orig;
        org.bukkit.inventory.ItemStack template = CraftItemStack.asBukkitCopy(src);
        for (int i = 0, n = bindings.size(); i < n && remaining > 0; i++) {
            BindingViewer b = bindings.get(i);
            remaining = b.inventory.insertAmountIntoSlice(b.virtualOffset, b.length, template, remaining, null);
        }
        if (remaining == orig) return ItemStack.EMPTY;
        src.setCount(remaining);
        if (src.isEmpty()) slot.setByPlayer(ItemStack.EMPTY); else slot.setChanged();
        menu.broadcastChanges();
        return ItemStack.EMPTY;
    }

    private static @Nullable SlotClickKind mapClickKind(int button, ContainerInput input) {
        return switch (input) {
            case PICKUP -> button == 1 ? SlotClickKind.RIGHT : SlotClickKind.LEFT;
            case THROW -> button == 1 ? SlotClickKind.DROP_ALL : SlotClickKind.DROP_ONE;
            default -> null;
        };
    }

    private static ItemStack toNms(org.bukkit.inventory.@Nullable ItemStack item) {
        return (item == null || item.isEmpty()) ? ItemStack.EMPTY : CraftItemStack.asNMSCopy(item);
    }

    private static org.bukkit.inventory.@Nullable ItemStack toBukkitOrNull(ItemStack item) {
        return item.isEmpty() ? null : CraftItemStack.asBukkitCopy(item);
    }

    private static final class BindingViewer implements VirtualInventoryViewer {
        final NativeContainerMenu menu;
        final AetherScheduler scheduler;
        final SharedVirtualInventory inventory;
        final int menuSlotOffset;
        final int virtualOffset;
        final int length;
        final long[] appliedRevisions;
        @Nullable Registration registration;

        BindingViewer(
                NativeContainerMenu menu, AetherScheduler scheduler, SharedVirtualInventory inventory,
                int menuSlotOffset, int virtualOffset, int length
        ) {
            this.menu = menu;
            this.scheduler = scheduler;
            this.inventory = inventory;
            this.menuSlotOffset = menuSlotOffset;
            this.virtualOffset = virtualOffset;
            this.length = length;
            this.appliedRevisions = new long[length];
        }

        @Override
        public void onSlotChanged(int virtualSlot, org.bukkit.inventory.@Nullable ItemStack newItem) {
            onSlotChanged(virtualSlot, newItem, Long.MAX_VALUE);
        }

        @Override
        public void onSlotChanged(int virtualSlot, org.bukkit.inventory.@Nullable ItemStack newItem, long revision) {
            int rel = virtualSlot - virtualOffset;
            if (rel < 0 || rel >= length || menu.isClosed()) return;
            int targetSlot = menuSlotOffset + rel;
            ItemStack nmsCopy = toNms(newItem);
            Runnable apply = () -> {
                if (revision >= appliedRevisions[rel]) {
                    appliedRevisions[rel] = revision;
                    menu.applySharedSlotUpdate(targetSlot, nmsCopy);
                }
            };
            if (menu.isOnViewerTickThread()) apply.run();
            else scheduler.runOnEntity(menu.viewer(), apply, null);
        }

        @Override
        public void onSlotsReloaded(org.bukkit.inventory.@Nullable ItemStack[] fullSnapshot, long revision) {
            if (menu.isClosed()) return;
            ItemStack[] slice = new ItemStack[length];
            for (int k = 0; k < length; k++) {
                int idx = virtualOffset + k;
                slice[k] = idx < fullSnapshot.length ? toNms(fullSnapshot[idx]) : ItemStack.EMPTY;
            }
            Runnable apply = () -> {
                for (int k = 0; k < length; k++) {
                    if (revision >= appliedRevisions[k]) {
                        appliedRevisions[k] = revision;
                        menu.applySharedSlotSilent(menuSlotOffset + k, slice[k]);
                    }
                }
                if (!menu.isClosed()) menu.broadcastChanges();
            };
            if (menu.isOnViewerTickThread()) apply.run();
            else scheduler.runOnEntity(menu.viewer(), apply, null);
        }

        @Override
        public void onInventoryFrozen() {
            // Always defer 1 tick so constructor-time opens of already-frozen inventories still close cleanly
            if (!menu.isClosed()) scheduler.deferOnEntity(menu.viewer(), menu::close, null);
        }

        @Override
        public boolean isActive() { return !menu.isClosed(); }
    }
}
