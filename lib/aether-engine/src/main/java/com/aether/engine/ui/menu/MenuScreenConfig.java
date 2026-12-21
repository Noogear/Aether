package com.aether.engine.ui.menu;

import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.ui.inventory.SharedVirtualInventory;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Package-private immutable configuration records transferred from {@link MenuScreen} to {@link NativeContainerMenu}. */
final class MenuScreenConfig {

    record SharedBinding(int menuSlotOffset, SharedVirtualInventory inventory, int virtualOffset, int length) {}

    record AsyncSlotSpec(int slot, @Nullable ItemStack placeholder, Supplier<CompletableFuture<@Nullable ItemStack>> futureFactory) {}

    record Slots(
            @Nullable ItemStack[] items,
            @Nullable Consumer<MenuClick>[] handlers,
            MenuScreen.@Nullable StagingSpec[] stagingSpecs,
            List<SharedBinding> sharedBindings
    ) {}

    record Callbacks(
            @Nullable Consumer<Player> closeHandler,
            @Nullable Consumer<MenuClick> playerInventoryClickHandler,
            @Nullable BiConsumer<Player, List<ItemStack>> stagingOverflowHandler
    ) {}

    record Options(
            boolean mergedLowerCanvas,
            boolean allowPlayerInventory,
            boolean returnStagingOnClose,
            long clickThrottleNanos
    ) {}

    record Snapshot(
            MenuKind kind,
            Slots slots,
            Callbacks callbacks,
            Options options,
            @Nullable AetherScheduler scheduler
    ) {}

    private MenuScreenConfig() {}
}
