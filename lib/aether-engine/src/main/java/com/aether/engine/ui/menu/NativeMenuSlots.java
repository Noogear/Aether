package com.aether.engine.ui.menu;

import com.aether.engine.item.InventoryOps;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Package-private NMS {@link Slot} implementations, container slot assembly, and anti-dupe
 * staging slot helpers for {@link NativeContainerMenu}.
 */
final class NativeMenuSlots {

    private NativeMenuSlots() {}

    static boolean buildTopSlots(
            NativeContainerMenu menu,
            SimpleContainer topContainer,
            NativeSharedBridge shared,
            MenuScreenConfig.Snapshot config,
            Consumer<Slot> slotAdder
    ) {
        int topSize = config.kind().size();
        MenuScreenConfig.Slots slotCfg = config.slots();
        boolean anyStaging = false;
        for (int i = 0; i < topSize; i++) {
            int x = NativeMenuGeometry.topSlotX(config.kind(), i);
            int y = NativeMenuGeometry.topSlotY(config.kind(), i);
            if (shared.isSharedSlot(i)) {
                slotAdder.accept(new LockedSlot(topContainer, i, x, y));
            } else if (slotCfg.stagingSpecs()[i] != null) {
                anyStaging = true;
                slotAdder.accept(new StagingSlot(menu, topContainer, i, x, y, slotCfg.stagingSpecs()[i], menu::isClosed));
            } else {
                org.bukkit.inventory.ItemStack item = slotCfg.items()[i];
                if (item != null && !item.isEmpty()) topContainer.setItem(i, CraftItemStack.asNMSCopy(item));
                slotAdder.accept(new LockedSlot(topContainer, i, x, y));
            }
        }
        return anyStaging;
    }

    static void buildMergedLowerSlots(
            SimpleContainer lowerCanvas, int topSize, int baseY,
            org.bukkit.inventory.@Nullable ItemStack[] items, Consumer<Slot> slotAdder
    ) {
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                addMergedLower(lowerCanvas, row * 9 + col, topSize, 8 + col * 18, baseY + row * 18, items, slotAdder);
            }
        }
        for (int col = 0; col < 9; col++) {
            addMergedLower(lowerCanvas, 27 + col, topSize, 8 + col * 18, baseY + 58, items, slotAdder);
        }
    }

    static org.bukkit.inventory.@Nullable ItemStack readStagingItem(
            SimpleContainer topContainer, MenuScreen.@Nullable StagingSpec[] stagingSpecs, int slot
    ) {
        if (slot < 0 || slot >= stagingSpecs.length || stagingSpecs[slot] == null) return null;
        ItemStack raw = topContainer.getItem(slot);
        return raw.isEmpty() ? null : CraftItemStack.asBukkitCopy(raw);
    }

    static List<org.bukkit.inventory.ItemStack> drainStagingItems(
            SimpleContainer topContainer, MenuScreen.@Nullable StagingSpec[] stagingSpecs
    ) {
        List<org.bukkit.inventory.ItemStack> drained = new ArrayList<>();
        for (int i = 0; i < stagingSpecs.length; i++) {
            if (stagingSpecs[i] == null) continue;
            ItemStack taken = topContainer.removeItemNoUpdate(i);
            if (!taken.isEmpty()) drained.add(CraftItemStack.asBukkitCopy(taken));
        }
        return drained;
    }

    static void returnAllStagingItems(
            org.bukkit.entity.Player viewer,
            SimpleContainer topContainer,
            MenuScreen.@Nullable StagingSpec[] stagingSpecs,
            @Nullable BiConsumer<org.bukkit.entity.Player, List<org.bukkit.inventory.ItemStack>> overflowHandler
    ) {
        List<org.bukkit.inventory.ItemStack> overflow = overflowHandler != null ? new ArrayList<>() : null;
        for (int i = 0; i < stagingSpecs.length; i++) {
            if (stagingSpecs[i] == null) continue;
            ItemStack taken = topContainer.removeItemNoUpdate(i);
            if (taken.isEmpty()) continue;
            org.bukkit.inventory.ItemStack bukkit = CraftItemStack.asBukkitCopy(taken);
            if (overflow != null) {
                int rem = InventoryOps.insertAmount(viewer.getInventory(), bukkit, bukkit.getAmount());
                if (rem > 0) {
                    bukkit.setAmount(rem);
                    overflow.add(bukkit);
                }
            } else {
                InventoryOps.insertOrDrop(viewer, bukkit, bukkit.getAmount());
            }
        }
        if (overflow != null && !overflow.isEmpty()) {
            Objects.requireNonNull(overflowHandler).accept(viewer, overflow);
        }
    }

    static ItemStack quickMoveStaging(
            NativeContainerMenu menu,
            List<Slot> slots,
            MenuScreen.@Nullable StagingSpec[] stagingSpecs,
            int topSize,
            int index
    ) {
        Slot slot = slots.get(index);
        if (!slot.hasItem()) return ItemStack.EMPTY;
        ItemStack source = slot.getItem();
        ItemStack snapshot = source.copy();
        boolean moved = index < topSize
                ? (stagingSpecs[index] != null && menu.moveIntoRange(source, topSize, slots.size(), true))
                : moveIntoStagingSlots(menu, stagingSpecs, topSize, source);
        if (!moved) return ItemStack.EMPTY;
        if (source.isEmpty()) slot.setByPlayer(ItemStack.EMPTY);
        else slot.setChanged();
        return snapshot;
    }

    private static boolean moveIntoStagingSlots(
            NativeContainerMenu menu,
            MenuScreen.@Nullable StagingSpec[] stagingSpecs,
            int topSize,
            ItemStack source
    ) {
        boolean moved = false;
        org.bukkit.inventory.ItemStack mirror = CraftItemStack.asBukkitMirror(source);
        for (int i = 0; i < topSize && !source.isEmpty(); i++) {
            MenuScreen.StagingSpec spec = stagingSpecs[i];
            if (spec != null && spec.filter().test(mirror) && menu.moveIntoRange(source, i, i + 1, false)) {
                moved = true;
            }
        }
        return moved;
    }

    private static void addMergedLower(
            SimpleContainer lowerCanvas, int local, int topSize, int x, int y,
            org.bukkit.inventory.@Nullable ItemStack[] items, Consumer<Slot> slotAdder
    ) {
        org.bukkit.inventory.ItemStack item = items[topSize + local];
        if (item != null && !item.isEmpty()) lowerCanvas.setItem(local, CraftItemStack.asNMSCopy(item));
        slotAdder.accept(new LockedSlot(lowerCanvas, local, x, y));
    }

    static final class LockedSlot extends Slot {
        LockedSlot(SimpleContainer container, int slot, int x, int y) { super(container, slot, x, y); }
        @Override public boolean mayPlace(ItemStack stack) { return false; }
        @Override public boolean mayPickup(Player player) { return false; }
        @Override public boolean allowModification(Player player) { return false; }
    }

    static final class StagingSlot extends Slot {
        private final MenuSession session;
        private final int slotIndex;
        private final MenuScreen.StagingSpec spec;
        private final BooleanSupplier isClosed;

        StagingSlot(
                MenuSession session, SimpleContainer container, int slot, int x, int y,
                MenuScreen.StagingSpec spec, BooleanSupplier isClosed
        ) {
            super(container, slot, x, y);
            this.session = session;
            this.slotIndex = slot;
            this.spec = spec;
            this.isClosed = isClosed;
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return !isClosed.getAsBoolean() && !stack.isEmpty() && spec.filter().test(CraftItemStack.asBukkitMirror(stack));
        }

        @Override public boolean mayPickup(Player player) { return !isClosed.getAsBoolean(); }
        @Override public int getMaxStackSize() { return spec.maxStackSize(); }

        @Override
        public void setChanged() {
            super.setChanged();
            if (!isClosed.getAsBoolean() && spec.onChange() != null) spec.onChange().accept(session, slotIndex);
        }
    }
}
