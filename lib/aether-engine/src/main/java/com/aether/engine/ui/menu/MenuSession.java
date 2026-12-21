package com.aether.engine.ui.menu;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Live handle for an open native container menu supporting flicker-free in-place slot/handler/title
 * updates, single-flight async slot rendering, slot locking, and atomic staging slot access.
 */
public interface MenuSession {

    Player viewer();

    int size();

    boolean isClosed();

    /** Updates the displayed item in a locked slot without altering its click handler (never overwrites staging/shared slots). */
    void updateSlot(int slot, @Nullable ItemStack item);

    /** Atomically updates both item and click handler in-place, arming the exact 15-bit {@code stateId} barrier on next flush. */
    void setSlot(int slot, @Nullable ItemStack item, @Nullable Consumer<MenuClick> onClick);

    /** Renders {@code placeholder} immediately and swaps in {@code future}'s result on the entity thread if still current. */
    void setAsyncSlot(
            int slot,
            @Nullable ItemStack placeholder,
            CompletableFuture<@Nullable ItemStack> future,
            @Nullable Consumer<MenuClick> onClick
    );

    void invalidateAsyncSlot(int slot);

    void invalidateAllAsyncSlots();

    /** Freezes {@code slot} with {@code processingOverlay} until {@code task} completes, then restores {@code restoreItem}. */
    void runSlotGuarded(
            int slot,
            @Nullable ItemStack processingOverlay,
            CompletableFuture<?> task,
            @Nullable ItemStack restoreItem
    );

    default void clearSlot(int slot) { updateSlot(slot, null); }

    default void clearSlotWithHandler(int slot) { setSlot(slot, null, null); }

    /** Updates the window title in-place via a single atomic {@code ClientboundBundlePacket} with zero cursor reset. */
    void updateTitle(Component newTitle);

    /** Returns a detached copy of the current item in a staging slot, or {@code null} if empty/non-staging. */
    @Nullable ItemStack stagingItem(int slot);

    /** Atomically removes and returns all non-empty items currently placed in staging slots. */
    List<ItemStack> drainStagingItems();

    void broadcastChanges();

    void close();
}
