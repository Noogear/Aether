package com.aether.engine.ui.inventory;

import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * Decoupled observer receiving incremental slot diffs and freeze notifications from a
 * {@link SharedVirtualInventory}. Allows menus, holograms, network mirrors, or automated
 * subsystems to observe live shared storage without coupling storage to any single UI layer.
 */
public interface VirtualInventoryViewer {

    /** Invoked outside the inventory lock whenever {@code virtualSlot} changes to {@code newItem} ({@code null} = empty). */
    void onSlotChanged(int virtualSlot, @Nullable ItemStack newItem);

    /** Revision-tagged variant preventing out-of-order cross-region ghost-item delivery. */
    default void onSlotChanged(int virtualSlot, @Nullable ItemStack newItem, long revision) {
        onSlotChanged(virtualSlot, newItem);
    }

    /** Batched reload notification (e.g. {@code loadFromBytes}) so viewers flush once instead of N times. */
    default void onSlotsReloaded(@Nullable ItemStack[] fullSnapshot, long revision) {
        for (int i = 0; i < fullSnapshot.length; i++) {
            onSlotChanged(i, fullSnapshot[i], revision);
        }
    }

    /** Invoked outside the inventory lock when the backing inventory is atomically invalidated and frozen. */
    void onInventoryFrozen();

    /** Returns {@code false} once this viewer is closed/retired so it can be pruned automatically. */
    default boolean isActive() {
        return true;
    }
}
