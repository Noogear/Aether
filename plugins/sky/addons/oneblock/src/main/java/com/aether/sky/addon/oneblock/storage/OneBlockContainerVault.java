package com.aether.sky.addon.oneblock.storage;

import com.aether.sky.addon.oneblock.rules.OneBlockSupplies;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress;
import com.aether.sky.addon.oneblock.stage.OneBlockContainerLayout;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.core.execution.ConditionExpr;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.ui.inventory.SharedVirtualInventory;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.virtualblock.VirtualFurnace;
import com.aether.engine.virtualblock.VirtualFurnaceKind;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig.ContainerSpec;
import com.aether.sky.addon.oneblock.runtime.OneBlockProgress.StageView;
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
import java.util.function.Predicate;

/**
 * Dual-mode container coordinator supporting full-cube storage blocks (barrels, shulker boxes,
 * dispensers, droppers) via {@link SharedVirtualInventory} and full smelting blocks (furnaces,
 * blast furnaces, smokers) via {@link VirtualFurnace}. Emptied containers remain in place until broken.
 */
public final class OneBlockContainerVault {

    /** Remaining items and accumulated smelting experience yielded when a container block is broken. */
    public record DrainResult(List<ItemStack> items, int experience) {
        public static final DrainResult EMPTY = new DrainResult(List.of(), 0);
    }

    /** Minimal container storage contract backed by {@link SharedVirtualInventory} or {@link VirtualFurnace}. */
    public interface ContainerHandle {
        public int size();
        public boolean isFrozen();
        public boolean isLit();
        public @Nullable ItemStack getItem(int slot);
        public void setItem(int slot, @Nullable ItemStack item);
        public int insertAmount(ItemStack template, int amount);
        public @Nullable ItemStack[] snapshotAll();
        public byte[] serializeAsBytes();
        default byte[] serializeOrEmpty() {
            return OneBlockContainerVault.isEmpty(this) ? OneBlockLiveProgress.EMPTY_BLOB : serializeAsBytes();
        }
        public void loadFromBytes(byte[] bytes);
        public void invalidateAndFreeze();
        public DrainResult drainAndFreeze(@Nullable World world, int x, int y, int z);
        public void onChange(@Nullable Consumer<ContainerHandle> listener);
        public @Nullable SharedVirtualInventory nativeInventory();
        public @Nullable VirtualFurnace nativeFurnace();
    }

    private static final class SharedContainerHandle implements ContainerHandle {
        private final SharedVirtualInventory delegate;

        public SharedContainerHandle(int size) {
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
        @Override public byte[] serializeOrEmpty() {
            @Nullable ItemStack[] snapshot = snapshotAll();
            return hasItems(snapshot) ? ItemStack.serializeItemsAsBytes(snapshot) : OneBlockLiveProgress.EMPTY_BLOB;
        }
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

        public FurnaceContainerHandle(VirtualFurnaceKind kind) {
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

    public OneBlockContainerVault(@Nullable ItemRegistry itemRegistry) {
        this(
                (spec, viewer) -> spec.build(itemRegistry, null, viewer, null),
                (menuKind, furnaceKind) -> furnaceKind != null
                        ? new FurnaceContainerHandle(furnaceKind)
                        : new SharedContainerHandle(menuKind.size())
        );
    }

    public OneBlockContainerVault(
            BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder,
            IntFunction<ContainerHandle> handleFactory
    ) {
        this(itemBuilder, (menuKind, furnaceKind) -> handleFactory.apply(menuKind.size()));
    }

    public OneBlockContainerVault(
            BiFunction<ItemSpec, @Nullable Player, ItemStack> itemBuilder,
            BiFunction<MenuKind, @Nullable VirtualFurnaceKind, ContainerHandle> handleFactory
    ) {
        this.itemBuilder = Objects.requireNonNull(itemBuilder, "itemBuilder");
        this.handleFactory = Objects.requireNonNull(handleFactory, "handleFactory");
    }

    /** Returns the active container handle for {@code live}'s current stage, creating it lazily. */
    public ContainerHandle getOrMaterialize(
            OneBlockLiveProgress live, StageView view, @Nullable Player viewer, @Nullable OneBlockProgressStore store
    ) {
        return getOrMaterialize(live, view, viewer, store, c -> true);
    }

    public ContainerHandle getOrMaterialize(
            OneBlockLiveProgress live, StageView view, @Nullable Player viewer,
            @Nullable OneBlockProgressStore store, Predicate<ConditionExpr> condTester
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
            ContainerSpec spec = Objects.requireNonNull(view.milestoneContainer(), "milestoneContainer");
            long seed = OneBlockProgress.stageSeed(live.sequence(), live.playerId(), live.stage(), 0x517CC1B727220A95L);
            OneBlockContainerLayout.populate(inv, spec, seed, viewer, itemBuilder, condTester);
            OneBlockSupplies.inspect(live, inv);
            live.markContainerInitialized(live.stage(), true);
        } else {
            live.markContainerInitialized(live.stage(), false);
        }
        track(live, inv, store);
        live.attachContainer(inv);
        if (store != null && view.isLootMilestone()) store.markDirty(live);
        return inv;
    }

    private static void track(OneBlockLiveProgress live, ContainerHandle inv, @Nullable OneBlockProgressStore store) {
        inv.onChange(changed -> {
            if (!changed.isFrozen()) {
                live.markContainerBlobDirty();
                if (store != null) store.markDirty(live);
            }
        });
    }

    /** Opens the native storage or smelting menu inline on the viewer's tick thread without advancing on close. */
    @TickThreadOnly
    public void openMenu(
            Player player, World world, int x, int y, int z,
            StageView view, OneBlockLiveProgress live, @Nullable OneBlockProgressStore store,
            Predicate<ConditionExpr> condTester, Consumer<Boolean> onLitChanged
    ) {
        MenuKind kind = Objects.requireNonNull(view.containerMenuKind(), "containerMenuKind");
        ContainerHandle inv = getOrMaterialize(live, view, player, store, condTester);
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
    public void handleClose(OneBlockLiveProgress live, ContainerHandle inv, @Nullable OneBlockProgressStore store) {
        if (inv.isFrozen()) return;
        if (!live.syncContainerBlob(inv, live.containerBlob() == null)) return;
        if (store != null) store.markDirty(live);
    }

    /**
     * Atomically freezes and closes any active viewer GUI, drains all remaining items and smelting
     * experience (skipping allocation for untouched regular containers), and advances the stage.
     */
    public DrainResult drainOnBreak(
            @Nullable Player player, @Nullable World world, int x, int y, int z,
            OneBlockLiveProgress live, StageView view, @Nullable OneBlockProgressStore store
    ) {
        return drainOnBreak(player, world, x, y, z, live, view, store, c -> true);
    }

    public DrainResult drainOnBreak(
            @Nullable Player player, @Nullable World world, int x, int y, int z,
            OneBlockLiveProgress live, StageView view, @Nullable OneBlockProgressStore store,
            Predicate<ConditionExpr> condTester
    ) {
        boolean hasPersistedItems = live.containerStage() == live.stage()
                && live.containerBlob() != null && live.containerBlob().length > 0;
        boolean needsMaterialize = view.isLootMilestone() || live.activeContainer() != null || hasPersistedItems;
        if (!needsMaterialize) {
            live.advanceStage();
            if (store != null) store.markDirty(live);
            return DrainResult.EMPTY;
        }
        getOrMaterialize(live, view, player, store, condTester);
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

    public static List<ItemStack> collectNonEmpty(@Nullable ItemStack[] snapshot) {
        List<ItemStack> remaining = null;
        for (ItemStack item : snapshot) {
            if (item != null && !item.isEmpty()) {
                if (remaining == null) remaining = new ArrayList<>(Math.min(snapshot.length, 8));
                remaining.add(item);
            }
        }
        return remaining == null ? List.of() : remaining;
    }

    public static boolean isEmpty(ContainerHandle inv) {
        if (inv.isLit()) return false;
        return !hasItems(inv.snapshotAll());
    }

    static boolean hasItems(@Nullable ItemStack[] snapshot) {
        for (ItemStack item : snapshot) {
            if (item != null && !item.isEmpty()) return true;
        }
        return false;
    }
}
