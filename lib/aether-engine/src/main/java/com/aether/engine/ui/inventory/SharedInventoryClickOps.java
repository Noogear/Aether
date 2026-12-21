package com.aether.engine.ui.inventory;

import com.aether.engine.item.ItemMatcher;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.world.item.ItemStack;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Predicate;

/**
 * Package-private pure atomic slot math for {@link SharedVirtualInventory} executed strictly
 * under the inventory's {@code ReentrantLock} (zero network IO, zero cross-region mutation).
 */
final class SharedInventoryClickOps {

    record ClickDelta(
            boolean changed,
            ItemStack newSlotItem,
            ItemStack newCarried,
            @Nullable ItemStack droppedItem
    ) {
        static ClickDelta unchanged(ItemStack slotItem, ItemStack carried) {
            return new ClickDelta(false, slotItem, carried, null);
        }
    }

    private SharedInventoryClickOps() {}

    static ClickDelta applyClick(
            ItemStack[] slots,
            int slotIndex,
            ItemStack carried,
            SharedVirtualInventory.SlotClickKind kind,
            int maxStackCap,
            @Nullable Predicate<org.bukkit.inventory.ItemStack> filter
    ) {
        ItemStack current = slots[slotIndex];
        return switch (kind) {
            case LEFT -> handleLeftClick(slots, slotIndex, current, carried, maxStackCap, filter);
            case RIGHT -> handleRightClick(slots, slotIndex, current, carried, maxStackCap, filter);
            case DROP_ONE -> handleDrop(slots, slotIndex, current, carried, false);
            case DROP_ALL -> handleDrop(slots, slotIndex, current, carried, true);
        };
    }

    private static ClickDelta handleLeftClick(
            ItemStack[] slots, int idx, ItemStack current, ItemStack carried,
            int maxStackCap, @Nullable Predicate<org.bukkit.inventory.ItemStack> filter
    ) {
        if (carried.isEmpty()) {
            if (current.isEmpty()) return ClickDelta.unchanged(current, carried);
            slots[idx] = ItemStack.EMPTY;
            return new ClickDelta(true, ItemStack.EMPTY, current, null);
        }
        if (!accepts(filter, carried)) return ClickDelta.unchanged(current, carried);
        int cap = effectiveCap(carried, maxStackCap);
        if (current.isEmpty()) {
            int move = Math.min(carried.getCount(), cap);
            ItemStack placed = carried.copyWithCount(move);
            slots[idx] = placed;
            return new ClickDelta(true, placed, remainingOf(carried, carried.getCount() - move), null);
        }
        if (ItemStack.isSameItemSameComponents(current, carried)) {
            int room = Math.max(0, cap - current.getCount());
            if (room == 0) return ClickDelta.unchanged(current, carried);
            int add = Math.min(room, carried.getCount());
            ItemStack merged = current.copyWithCount(current.getCount() + add);
            slots[idx] = merged;
            return new ClickDelta(true, merged, remainingOf(carried, carried.getCount() - add), null);
        }
        if (carried.getCount() <= cap) {
            slots[idx] = carried;
            return new ClickDelta(true, carried, current, null);
        }
        return ClickDelta.unchanged(current, carried);
    }

    private static ClickDelta handleRightClick(
            ItemStack[] slots, int idx, ItemStack current, ItemStack carried,
            int maxStackCap, @Nullable Predicate<org.bukkit.inventory.ItemStack> filter
    ) {
        if (carried.isEmpty()) {
            if (current.isEmpty()) return ClickDelta.unchanged(current, carried);
            int take = (current.getCount() + 1) / 2;
            ItemStack nextSlot = remainingOf(current, current.getCount() - take);
            slots[idx] = nextSlot;
            return new ClickDelta(true, nextSlot, current.copyWithCount(take), null);
        }
        if (!accepts(filter, carried)) return ClickDelta.unchanged(current, carried);
        int cap = effectiveCap(carried, maxStackCap);
        if (current.isEmpty()) {
            ItemStack placed = carried.copyWithCount(1);
            slots[idx] = placed;
            return new ClickDelta(true, placed, remainingOf(carried, carried.getCount() - 1), null);
        }
        if (ItemStack.isSameItemSameComponents(current, carried) && current.getCount() < cap) {
            ItemStack merged = current.copyWithCount(current.getCount() + 1);
            slots[idx] = merged;
            return new ClickDelta(true, merged, remainingOf(carried, carried.getCount() - 1), null);
        }
        return ClickDelta.unchanged(current, carried);
    }

    private static ClickDelta handleDrop(
            ItemStack[] slots, int idx, ItemStack current, ItemStack carried, boolean wholeStack
    ) {
        if (current.isEmpty() || !carried.isEmpty()) return ClickDelta.unchanged(current, carried);
        int take = wholeStack ? current.getCount() : 1;
        ItemStack dropped = current.copyWithCount(take);
        ItemStack nextSlot = remainingOf(current, current.getCount() - take);
        slots[idx] = nextSlot;
        return new ClickDelta(true, nextSlot, carried, dropped);
    }

    static int mergePartial(
            ItemStack[] slots, int fromInclusive, int toExclusive, ItemStack template, int remaining, int cap,
            IntArrayList dirtyIndices, List<ItemStack> dirtyValues
    ) {
        for (int i = fromInclusive; i < toExclusive && remaining > 0; i++) {
            ItemStack cur = slots[i];
            if (cur.isEmpty() || !ItemStack.isSameItemSameComponents(cur, template) || cur.getCount() >= cap) continue;
            int add = Math.min(cap - cur.getCount(), remaining);
            ItemStack merged = cur.copyWithCount(cur.getCount() + add);
            slots[i] = merged;
            dirtyIndices.add(i);
            dirtyValues.add(merged.copy());
            remaining -= add;
        }
        return remaining;
    }

    static int fillEmpty(
            ItemStack[] slots, int fromInclusive, int toExclusive, ItemStack template, int remaining, int cap,
            IntArrayList dirtyIndices, List<ItemStack> dirtyValues
    ) {
        for (int i = fromInclusive; i < toExclusive && remaining > 0; i++) {
            if (!slots[i].isEmpty()) continue;
            int add = Math.min(cap, remaining);
            ItemStack placed = template.copyWithCount(add);
            slots[i] = placed;
            dirtyIndices.add(i);
            dirtyValues.add(placed.copy());
            remaining -= add;
        }
        return remaining;
    }

    static int extractMatching(
            ItemStack[] slots, ItemMatcher matcher, int maxAmount,
            @Nullable List<org.bukkit.inventory.ItemStack> extractedOut,
            IntArrayList dirtyIndices, List<ItemStack> dirtyValues
    ) {
        int needed = maxAmount;
        for (int i = 0; i < slots.length && needed > 0; i++) {
            ItemStack cur = slots[i];
            if (cur.isEmpty() || !matcher.matches(CraftItemStack.asBukkitMirror(cur))) continue;
            int take = Math.min(cur.getCount(), needed);
            if (extractedOut != null) extractedOut.add(CraftItemStack.asBukkitCopy(cur.copyWithCount(take)));
            ItemStack next = remainingOf(cur, cur.getCount() - take);
            slots[i] = next;
            dirtyIndices.add(i);
            dirtyValues.add(next.copy());
            needed -= take;
        }
        return maxAmount - needed;
    }

    static boolean accepts(@Nullable Predicate<org.bukkit.inventory.ItemStack> filter, ItemStack stack) {
        return filter == null || filter.test(CraftItemStack.asBukkitMirror(stack));
    }

    static int effectiveCap(ItemStack stack, int maxStackCap) {
        return Math.max(1, Math.min(stack.getMaxStackSize(), maxStackCap));
    }

    static ItemStack remainingOf(ItemStack source, int remainingCount) {
        return remainingCount <= 0 ? ItemStack.EMPTY : source.copyWithCount(remainingCount);
    }

    static boolean exactMatch(ItemStack a, ItemStack b) {
        if (a.isEmpty() && b.isEmpty()) return true;
        return a.getCount() == b.getCount() && ItemStack.isSameItemSameComponents(a, b);
    }

    static ItemStack toNmsCopy(org.bukkit.inventory.@Nullable ItemStack item) {
        return (item == null || item.isEmpty()) ? ItemStack.EMPTY : CraftItemStack.asNMSCopy(item);
    }

    static org.bukkit.inventory.@Nullable ItemStack toBukkitOrNull(ItemStack nms) {
        return nms.isEmpty() ? null : CraftItemStack.asBukkitCopy(nms);
    }
}
