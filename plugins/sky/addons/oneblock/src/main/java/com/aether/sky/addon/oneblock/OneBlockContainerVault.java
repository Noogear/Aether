package com.aether.sky.addon.oneblock;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.ui.inventory.SharedVirtualInventory;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.virtualblock.VirtualFurnace;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.sky.addon.oneblock.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.OneBlockProgress.StageView;
import net.kyori.adventure.text.Component;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * Dual-mode container coordinator supporting full-cube storage blocks (barrels, shulker boxes,
 * dispensers, droppers) via {@link SharedVirtualInventory} and full smelting blocks (furnaces,
 * blast furnaces, smokers) via {@link VirtualFurnace}. Emptied containers remain in place until broken.
 */
final class OneBlockContainerVault {

    /** Remaining items and accumulated smelting experience yielded when a container block is broken. */
    record DrainResult(List<ItemStack> items, int experience) {
        static final DrainResult EMPTY = new DrainResult(List.of(), 0);
    }

    /** Minimal container storage contract backed by {@link SharedVirtualInventory} or {@link VirtualFurnace}. */
    interface ContainerHandle {
        int size();
        boolean isFrozen();
        boolean isLit();
        @Nullable ItemStack getItem(int slot);
        void setItem(int slot, @Nullable ItemStack item);
        int insertAmount(ItemStack template, int amount);
        @Nullable ItemStack[] snapshotAll();
        byte[] serializeAsBytes();
        void loadFromBytes(byte[] bytes);
        void invalidateAndFreeze();
        DrainResult drainAndFreeze(@Nullable World world, int x, int y, int z);
        void onChange(@Nullable Consumer<ContainerHandle> listener);
        @Nullable SharedVirtualInventory nativeInventory();
        @Nullable VirtualFurnace nativeFurnace();
    }

    private static final class SharedContainerHandle implements ContainerHandle {
        private final SharedVirtualInventory delegate;

        SharedContainerHandle(int size) {
            this.delegate = new SharedVirtualInventory(size, 64, null);
        }

        @Override public int size() { return delegate.size(); }
        @Override public boolean isFrozen() { return delegate.isFrozen(); }
        @Override public boolean isLit() { return false; }
        @Override public @Nullable ItemStack getItem(int slot) { return delegate.getItem(slot); }
        @Override public void setItem(int slot, @Nullable ItemStack item) { delegate.setItem(slot, item); }
        @Override public int insertAmount(ItemStack template, int amount) { return delegate.insertAmount(template, amount); }
        @Override public @Nullable ItemStack[] snapshotAll() { return delegate.snapshotSlice(0, delegate.size()); }
        @Override public byte[] serializeAsBytes() { return delegate.serializeAsBytes(); }
        @Override public void loadFromBytes(byte[] bytes) { delegate.loadFromBytes(bytes); }
        @Override public void invalidateAndFreeze() { delegate.invalidateAndFreeze(); }
        @Override public DrainResult drainAndFreeze(@Nullable World world, int x, int y, int z) {
            delegate.invalidateAndFreeze();
            return new DrainResult(collectNonEmpty(snapshotAll()), 0);
        }
        @Override public void onChange(@Nullable Consumer<ContainerHandle> listener) {
            delegate.onChange(listener == null ? null : ignored -> listener.accept(this));
        }
        @Override public SharedVirtualInventory nativeInventory() { return delegate; }
        @Override public @Nullable VirtualFurnace nativeFurnace() { return null; }
    }

    private static final class FurnaceContainerHandle implements ContainerHandle {
        private final VirtualFurnace delegate;

        FurnaceContainerHandle(VirtualFurnaceKind kind) {
            this.delegate = VirtualFurnace.create(kind);
        }

        @Override public int size() { return delegate.size(); }
        @Override public boolean isFrozen() { return delegate.isFrozen(); }
        @Override public boolean isLit() { return delegate.isLit(); }
        @Override public @Nullable ItemStack getItem(int slot) { return delegate.getItem(slot); }
        @Override public void setItem(int slot, @Nullable ItemStack item) { delegate.setItem(slot, item); }
        @Override public int insertAmount(ItemStack template, int amount) {
            for (int i = 0; i < delegate.size(); i++) {
                ItemStack cur = delegate.getItem(i);
                if (cur == null || cur.isEmpty()) {
                    delegate.setItem(i, template.asQuantity(Math.min(amount, template.getMaxStackSize())));
                    return Math.max(0, amount - template.getMaxStackSize());
                }
            }
            return amount;
        }
        @Override public @Nullable ItemStack[] snapshotAll() { return delegate.snapshotSlots(); }
        @Override public byte[] serializeAsBytes() { return delegate.serializeAsBytes(); }
        @Override public void loadFromBytes(byte[] bytes) { delegate.loadFromBytes(bytes); }
        @Override public void invalidateAndFreeze() { delegate.invalidateAndFreeze(); }
        @Override public DrainResult drainAndFreeze(@Nullable World world, int x, int y, int z) {
            if (world != null) {
                VirtualFurnace.DrainResult res = delegate.drainAndFreeze(world, x, y, z);
                return new DrainResult(res.items(), res.experience());
            }
            delegate.invalidateAndFreeze();
            return new DrainResult(collectNonEmpty(snapshotAll()), 0);
        }
        @Override public void onChange(@Nullable Consumer<ContainerHandle> listener) {
            delegate.onChange(listener == null ? null : () -> listener.accept(this));
        }
        @Override public @Nullable SharedVirtualInventory nativeInventory() { return null; }
        @Override public VirtualFurnace nativeFurnace() { return delegate; }
    }

    private final BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder;
    private final BiFunction<MenuKind, @Nullable VirtualFurnaceKind, ContainerHandle> handleFactory;

    OneBlockContainerVault(@Nullable ItemRegistry itemRegistry) {
        this(
                (spec, viewer) -> spec.build(itemRegistry, null, viewer, null),
                (menuKind, furnaceKind) -> furnaceKind != null
                        ? new FurnaceContainerHandle(furnaceKind)
                        : new SharedContainerHandle(menuKind.size())
        );
    }

    OneBlockContainerVault(
            BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder,
            IntFunction<ContainerHandle> handleFactory
    ) {
        this(itemBuilder, (menuKind, furnaceKind) -> handleFactory.apply(menuKind.size()));
    }

    OneBlockContainerVault(
            BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder,
            BiFunction<MenuKind, @Nullable VirtualFurnaceKind, ContainerHandle> handleFactory
    ) {
        this.itemBuilder = Objects.requireNonNull(itemBuilder, "itemBuilder");
        this.handleFactory = Objects.requireNonNull(handleFactory, "handleFactory");
    }

    /** Returns the active container handle for {@code live}'s current stage, creating it lazily. */
    ContainerHandle getOrMaterialize(
            OneBlockLiveProgress live, StageView view, @Nullable Player viewer, @Nullable OneBlockProgressStore store
    ) {
        MenuKind kind = Objects.requireNonNull(view.containerMenuKind(), "containerMenuKind");
        ContainerHandle existing = live.activeContainer();
        if (existing != null && !existing.isFrozen()
                && live.containerStage() == live.stage() && existing.size() == kind.size()) {
            return existing;
        }
        ContainerHandle inv = handleFactory.apply(kind, view.furnaceKind());
        if (live.containerStage() == live.stage()) {
            byte[] saved = live.containerBlob();
            if (saved != null && saved.length > 0) {
                inv.loadFromBytes(saved);
            }
        } else if (view.isLootMilestone()) {
            populateDeterministicLoot(inv, live, view.phase().container(), viewer);
            live.markContainerInitialized(live.stage(), true);
            if (store != null) store.markDirty(live);
        } else {
            live.markContainerInitialized(live.stage(), false);
        }
        inv.onChange(changed -> {
            if (!changed.isFrozen()) {
                live.markContainerBlobDirty();
                if (store != null) store.markDirty(live);
            }
        });
        live.attachContainer(inv);
        return inv;
    }

    /** Opens the native storage or smelting menu inline on the viewer's tick thread without advancing on close. */
    @TickThreadOnly
    void openMenu(
            Player player, World world, int x, int y, int z,
            StageView view, OneBlockLiveProgress live, @Nullable OneBlockProgressStore store,
            Consumer<Boolean> onLitChanged
    ) {
        MenuKind kind = Objects.requireNonNull(view.containerMenuKind(), "containerMenuKind");
        ContainerHandle inv = getOrMaterialize(live, view, player, store);
        Component title = view.containerTitle() != null ? view.containerTitle() : Component.empty();
        VirtualFurnace furnace = inv.nativeFurnace();
        if (furnace != null) {
            int openedStage = live.stage();
            furnace.openMenu(
                    player, world, x, y, z, title,
                    () -> live.stage() == openedStage,
                    lit -> {
                        live.setFurnaceLit(lit);
                        onLitChanged.accept(lit);
                    },
                    () -> handleClose(live, inv, store)
            );
            return;
        }
        SharedVirtualInventory nativeInv = Objects.requireNonNull(inv.nativeInventory(), "SharedVirtualInventory required");
        MenuScreen.create(kind, title)
                .allowPlayerInventory(true)
                .bindSharedInventory(0, nativeInv, 0, kind.size())
                .onClose(viewer -> handleClose(live, inv, store))
                .open(player);
    }

    /**
     * Persists the container state lazily on close while keeping the container block (even when empty)
     * in place until the player breaks it.
     */
    void handleClose(OneBlockLiveProgress live, ContainerHandle inv, @Nullable OneBlockProgressStore store) {
        if (inv.isFrozen()) return;
        if (!live.consumeContainerBlobDirty() && live.containerBlob() != null) return;
        byte[] blob = isEmpty(inv) ? OneBlockLiveProgress.EMPTY_BLOB : inv.serializeAsBytes();
        live.updateContainerState(live.stage(), blob);
        if (store != null) store.markDirty(live);
    }

    /**
     * Atomically freezes and closes any active viewer GUI, drains all remaining items and smelting
     * experience (skipping allocation for untouched regular containers), and advances the stage.
     */
    DrainResult drainOnBreak(
            @Nullable Player player, @Nullable World world, int x, int y, int z,
            OneBlockLiveProgress live, StageView view, @Nullable OneBlockProgressStore store
    ) {
        boolean hasPersistedItems = live.containerStage() == live.stage()
                && live.containerBlob() != null && live.containerBlob().length > 0;
        boolean needsMaterialize = view.isLootMilestone() || live.activeContainer() != null || hasPersistedItems;
        if (!needsMaterialize) {
            live.advanceStage();
            if (store != null) store.markDirty(live);
            return DrainResult.EMPTY;
        }
        getOrMaterialize(live, view, player, store);
        ContainerHandle claimed = live.claimAnyContainer();
        if (claimed == null) {
            live.advanceStage();
            if (store != null) store.markDirty(live);
            return DrainResult.EMPTY;
        }
        DrainResult drained = claimed.drainAndFreeze(world, x, y, z);
        live.advanceStage();
        if (store != null) store.markDirty(live);
        return drained;
    }

    static List<ItemStack> collectNonEmpty(@Nullable ItemStack[] snapshot) {
        List<ItemStack> remaining = null;
        for (ItemStack item : snapshot) {
            if (item != null && !item.isEmpty()) {
                if (remaining == null) remaining = new ArrayList<>(Math.min(snapshot.length, 8));
                remaining.add(item);
            }
        }
        return remaining == null ? List.of() : remaining;
    }

    private void populateDeterministicLoot(
            ContainerHandle inv, OneBlockLiveProgress live, ContainerSpec spec, @Nullable Player viewer
    ) {
        int slotCount = inv.size();
        int rolls = Math.min(spec.rolls(), slotCount);
        long seed = OneBlockProgress.stageSeed(live.islandId(), live.playerId(), live.stage(), 0x517CC1B727220A95L);
        for (int i = 0; i < rolls; i++) {
            seed = OneBlockProgress.splitMix64(seed);
            ItemSpec itemSpec = spec.pickLoot(seed).item();
            ItemStack built = itemBuilder.apply(itemSpec, viewer);
            if (built.isEmpty()) continue;
            seed = OneBlockProgress.splitMix64(seed);
            int slot = findFreeSlot(inv, Math.floorMod(Long.hashCode(seed), slotCount), slotCount);
            if (slot >= 0) inv.setItem(slot, built);
            else inv.insertAmount(built, built.getAmount());
        }
    }

    private static int findFreeSlot(ContainerHandle inv, int start, int slotCount) {
        for (int offset = 0; offset < slotCount; offset++) {
            int slot = (start + offset) % slotCount;
            ItemStack current = inv.getItem(slot);
            if (current == null || current.isEmpty()) return slot;
        }
        return -1;
    }

    static boolean isEmpty(ContainerHandle inv) {
        if (inv.isLit()) return false;
        @Nullable ItemStack[] snapshot = inv.snapshotAll();
        for (ItemStack item : snapshot) {
            if (item != null && !item.isEmpty()) return false;
        }
        return true;
    }
}
