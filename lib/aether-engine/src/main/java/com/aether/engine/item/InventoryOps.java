package com.aether.engine.item;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Zero-{@code ItemMeta}, slot-indexed inventory operations avoiding full {@code getContents()} array copies.
 * Automatically scopes {@link PlayerInventory} operations to storage slots {@code 0..35} so armor and
 * offhand slots are never overwritten or stripped.
 */
@HotPath
@RegionThreadOnly
public final class InventoryOps {

    private static final int PLAYER_STORAGE_SLOTS = 36;

    private InventoryOps() {}

    /** Counts total items in storage slots satisfying {@code matcher}. */
    public static int countMatching(Inventory inventory, ItemMatcher matcher) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(matcher, "matcher");
        int limit = storageLimit(inventory);
        int total = 0;
        for (int i = 0; i < limit; i++) {
            ItemStack slot = inventory.getItem(i);
            if (matcher.matches(slot) && slot != null) {
                total += slot.getAmount();
            }
        }
        return total;
    }

    /** Counts total items in storage slots similar to {@code template} via Paper native {@link ItemStack#isSimilar}. */
    public static int countSimilar(Inventory inventory, ItemStack template) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(template, "template");
        if (template.isEmpty()) {
            return 0;
        }
        int limit = storageLimit(inventory);
        int total = 0;
        for (int i = 0; i < limit; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot != null && !slot.isEmpty() && slot.isSimilar(template)) {
                total += slot.getAmount();
            }
        }
        return total;
    }

    /** Computes maximum additional quantity of {@code template} that fits without mutating the inventory. */
    public static int availableSpace(Inventory inventory, ItemStack template) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(template, "template");
        if (template.isEmpty()) {
            return 0;
        }
        int stackCap = effectiveStackCap(inventory, template);
        int limit = storageLimit(inventory);
        int space = 0;
        for (int i = 0; i < limit; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot == null || slot.isEmpty()) {
                space += stackCap;
            } else if (slot.isSimilar(template) && slot.getAmount() < stackCap) {
                space += stackCap - slot.getAmount();
            }
        }
        return space;
    }

    /**
     * Inserts up to {@code stack.getAmount()} items without mutating {@code stack}.
     * Returns the remaining uninserted amount ({@code 0} when fully inserted).
     */
    public static int insert(Inventory inventory, ItemStack stack) {
        Objects.requireNonNull(stack, "stack");
        if (stack.isEmpty()) {
            return 0;
        }
        return insertAmount(inventory, stack, stack.getAmount());
    }

    /**
     * Inserts up to {@code amount} copies of {@code template}, merging into existing partial stacks first
     * and then filling empty storage slots. Returns the remaining uninserted count.
     */
    public static int insertAmount(Inventory inventory, ItemStack template, int amount) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(template, "template");
        if (template.isEmpty() || amount <= 0) {
            return Math.max(0, amount);
        }
        int stackCap = effectiveStackCap(inventory, template);
        int limit = storageLimit(inventory);
        int remaining = mergeIntoExisting(inventory, template, amount, stackCap, limit);
        if (remaining > 0) {
            remaining = fillEmptySlots(inventory, template, remaining, stackCap, limit);
        }
        return remaining;
    }

    /**
     * Inserts up to {@code amount} copies of {@code template} into the player's storage slots, dropping any
     * overflow cleanly at the player's location in max-stack chunks. Returns the number of dropped items.
     */
    public static int insertOrDrop(Player player, ItemStack template, int amount) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(template, "template");
        if (template.isEmpty() || amount <= 0) {
            return 0;
        }
        int remaining = insertAmount(player.getInventory(), template, amount);
        if (remaining <= 0) {
            return 0;
        }
        World world = player.getWorld();
        Location dropLoc = player.getLocation();
        int stackCap = Math.max(1, template.getMaxStackSize());
        int dropped = remaining;
        while (remaining > 0) {
            int chunk = Math.min(stackCap, remaining);
            ItemStack drop = template.clone();
            drop.setAmount(chunk);
            world.dropItemNaturally(dropLoc, drop);
            remaining -= chunk;
        }
        return dropped;
    }

    /**
     * Extracts up to {@code maxAmount} matching items from storage slots, optionally emitting each removed
     * stack slice to {@code extractedSink}. Returns the total number of items removed.
     */
    public static int extract(
            Inventory inventory,
            ItemMatcher matcher,
            int maxAmount,
            @Nullable Consumer<ItemStack> extractedSink
    ) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(matcher, "matcher");
        if (maxAmount <= 0) {
            return 0;
        }
        int limit = storageLimit(inventory);
        int needed = maxAmount;
        for (int i = 0; i < limit && needed > 0; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot == null || !matcher.matches(slot)) {
                continue;
            }
            int take = Math.min(slot.getAmount(), needed);
            emitSlice(slot, take, extractedSink);
            if (take == slot.getAmount()) {
                inventory.setItem(i, null);
            } else {
                slot.setAmount(slot.getAmount() - take);
                inventory.setItem(i, slot);
            }
            needed -= take;
        }
        return maxAmount - needed;
    }

    /** Removes up to {@code maxAmount} matching items and returns the actual removed count. */
    public static int remove(Inventory inventory, ItemMatcher matcher, int maxAmount) {
        return extract(inventory, matcher, maxAmount, null);
    }

    /** Atomically removes {@code exactAmount} matching items only if enough items are present. */
    public static boolean removeExact(Inventory inventory, ItemMatcher matcher, int exactAmount) {
        if (exactAmount <= 0) {
            return true;
        }
        if (countMatching(inventory, matcher) < exactAmount) {
            return false;
        }
        return extract(inventory, matcher, exactAmount, null) == exactAmount;
    }

    private static int mergeIntoExisting(
            Inventory inventory,
            ItemStack template,
            int remaining,
            int stackCap,
            int limit
    ) {
        for (int i = 0; i < limit && remaining > 0; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot == null || slot.isEmpty() || !slot.isSimilar(template)) {
                continue;
            }
            int room = stackCap - slot.getAmount();
            if (room <= 0) {
                continue;
            }
            int add = Math.min(room, remaining);
            slot.setAmount(slot.getAmount() + add);
            inventory.setItem(i, slot);
            remaining -= add;
        }
        return remaining;
    }

    private static int fillEmptySlots(
            Inventory inventory,
            ItemStack template,
            int remaining,
            int stackCap,
            int limit
    ) {
        for (int i = 0; i < limit && remaining > 0; i++) {
            ItemStack slot = inventory.getItem(i);
            if (slot != null && !slot.isEmpty()) {
                continue;
            }
            int add = Math.min(stackCap, remaining);
            ItemStack copy = template.clone();
            copy.setAmount(add);
            inventory.setItem(i, copy);
            remaining -= add;
        }
        return remaining;
    }

    private static void emitSlice(ItemStack slot, int take, @Nullable Consumer<ItemStack> sink) {
        if (sink == null) {
            return;
        }
        ItemStack slice = slot.clone();
        slice.setAmount(take);
        sink.accept(slice);
    }

    private static int storageLimit(Inventory inventory) {
        return inventory instanceof PlayerInventory
                ? Math.min(PLAYER_STORAGE_SLOTS, inventory.getSize())
                : inventory.getSize();
    }

    private static int effectiveStackCap(Inventory inventory, ItemStack template) {
        return Math.max(1, Math.min(template.getMaxStackSize(), inventory.getMaxStackSize()));
    }
}
