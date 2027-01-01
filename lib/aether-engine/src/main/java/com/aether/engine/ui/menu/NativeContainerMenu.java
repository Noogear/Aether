package com.aether.engine.ui.menu;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.runtime.AetherServiceHub;
import net.kyori.adventure.text.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.bukkit.craftbukkit.inventory.CraftInventory;
import org.bukkit.craftbukkit.inventory.CraftInventoryView;
import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryView;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Package-private pure NMS {@link AbstractContainerMenu} backing {@link MenuScreen}.
 * Delegates geometry to {@link NativeMenuGeometry}, protocol sync to {@link NativeMenuSync},
 * click guards to {@link NativeMenuState}, and shared regions to {@link NativeSharedBridge}.
 */
@TickThreadOnly
final class NativeContainerMenu extends AbstractContainerMenu implements MenuSession {

    private static final Logger LOGGER = LoggerFactory.getLogger(NativeContainerMenu.class);

    private final ServerPlayer nmsViewer;
    private final Player viewer;
    private final Inventory playerInventory;
    private final int topSize, managedSize;
    private final boolean mergedLowerCanvas, hasStagingSlots, allowPlayerInventory, returnStagingOnClose;
    private final SimpleContainer topContainer;
    private final @Nullable SimpleContainer lowerCanvas;
    private final @Nullable Consumer<MenuClick>[] handlers;
    private final MenuScreen.@Nullable StagingSpec[] stagingSpecs;
    private final NativeSharedBridge shared;
    private final NativeMenuState state;
    private final @Nullable Consumer<Player> closeHandler;
    private final @Nullable Consumer<MenuClick> playerInvClickHandler;
    private final @Nullable BiConsumer<Player, List<org.bukkit.inventory.ItemStack>> stagingOverflowHandler;
    private @Nullable AetherScheduler scheduler;
    private @Nullable AsyncSlotController asyncController;
    private @Nullable CraftInventoryView<NativeContainerMenu, CraftInventory> bukkitView;
    private boolean closed;

    NativeContainerMenu(int syncId, Inventory playerInventory, ServerPlayer nmsViewer, MenuScreenConfig.Snapshot config) {
        super(NativeMenuGeometry.menuTypeFor(config.kind()), syncId);
        this.nmsViewer = nmsViewer;
        this.viewer = (Player) playerInventory.player.getBukkitEntity();
        this.playerInventory = playerInventory;
        this.topSize = config.kind().size();
        MenuScreenConfig.Slots slotCfg = config.slots();
        MenuScreenConfig.Callbacks cb = config.callbacks();
        MenuScreenConfig.Options opt = config.options();
        this.mergedLowerCanvas = opt.mergedLowerCanvas();
        this.managedSize = topSize + (mergedLowerCanvas ? MenuScreen.LOWER_CANVAS_SLOTS : 0);
        this.topContainer = new SimpleContainer(topSize);
        this.lowerCanvas = mergedLowerCanvas ? new SimpleContainer(MenuScreen.LOWER_CANVAS_SLOTS) : null;
        this.handlers = slotCfg.handlers();
        this.stagingSpecs = slotCfg.stagingSpecs();
        this.allowPlayerInventory = opt.allowPlayerInventory();
        this.returnStagingOnClose = opt.returnStagingOnClose();
        this.closeHandler = cb.closeHandler();
        this.playerInvClickHandler = cb.playerInventoryClickHandler();
        this.stagingOverflowHandler = cb.stagingOverflowHandler();
        this.scheduler = config.scheduler();
        this.state = new NativeMenuState(managedSize, opt.clickThrottleNanos(), NativeMenuSync.resolveClickRing(nmsViewer));
        this.shared = new NativeSharedBridge(this, topContainer, topSize, slotCfg.sharedBindings());
        this.hasStagingSlots = NativeMenuSlots.buildTopSlots(this, topContainer, shared, config, this::addSlot);
        int baseY = NativeMenuGeometry.playerInventoryY(config.kind());
        if (lowerCanvas != null) {
            NativeMenuSlots.buildMergedLowerSlots(lowerCanvas, topSize, baseY, slotCfg.items(), this::addSlot);
        } else {
            addStandardInventorySlots(playerInventory, 8, baseY);
        }
    }

    @Override public Player viewer() { return viewer; }
    @Override public int size() { return managedSize; }
    @Override public boolean isClosed() { return closed; }
    @Override
    public void close() {
        ensureEntityThread();
        viewer.closeInventory();
    }
    @Override
    public void invalidateAsyncSlot(int slot) {
        checkManagedSlot(slot);
        if (asyncController != null) asyncController.invalidate(slot);
    }
    @Override public void invalidateAllAsyncSlots() { if (asyncController != null) asyncController.invalidateAll(); }
    @Override public boolean stillValid(net.minecraft.world.entity.player.Player player) { return !closed; }

    @Override
    public void updateSlot(int slot, org.bukkit.inventory.@Nullable ItemStack item) {
        ensureEntityThread();
        checkManagedSlot(slot);
        if (!closed && isMutableButtonSlot(slot)) setManagedItem(slot, EngineInternals.toNmsCopy(item));
    }

    @Override
    public void setSlot(int slot, org.bukkit.inventory.@Nullable ItemStack item, @Nullable Consumer<MenuClick> onClick) {
        ensureEntityThread();
        checkManagedSlot(slot);
        if (closed || !isMutableButtonSlot(slot)) return;
        if (asyncController != null) asyncController.invalidate(slot);
        setManagedItem(slot, EngineInternals.toNmsCopy(item));
        handlers[slot] = onClick;
        state.markSlotStructureChanged(slot);
    }

    @Override
    public void setAsyncSlot(int slot, org.bukkit.inventory.@Nullable ItemStack placeholder,
                             CompletableFuture<org.bukkit.inventory.@Nullable ItemStack> future, @Nullable Consumer<MenuClick> onClick) {
        Objects.requireNonNull(future, "future");
        ensureEntityThread();
        checkManagedSlot(slot);
        if (!closed && isMutableButtonSlot(slot)) requireAsyncController().renderAsync(slot, placeholder, future, onClick, true);
    }

    void renderInitialAsyncSlot(int slot, org.bukkit.inventory.@Nullable ItemStack placeholder,
                                CompletableFuture<org.bukkit.inventory.@Nullable ItemStack> future) {
        Objects.requireNonNull(future, "future");
        checkManagedSlot(slot);
        if (!closed && isMutableButtonSlot(slot)) requireAsyncController().renderAsync(slot, placeholder, future, null, false);
    }

    void applyAsyncPlaceholder(
            int slot, org.bukkit.inventory.@Nullable ItemStack placeholder,
            @Nullable Consumer<MenuClick> onClick, boolean updateHandler
    ) {
        setManagedItem(slot, EngineInternals.toNmsCopy(placeholder));
        if (updateHandler) {
            handlers[slot] = onClick;
            state.markSlotStructureChanged(slot);
        }
    }

    @Override
    public void runSlotGuarded(int slot, org.bukkit.inventory.@Nullable ItemStack overlay, CompletableFuture<?> task,
                               org.bukkit.inventory.@Nullable ItemStack restore) {
        Objects.requireNonNull(task, "task");
        ensureEntityThread();
        checkManagedSlot(slot);
        if (closed || !isMutableButtonSlot(slot) || !state.tryLockSlot(slot)) return;
        long expectedGen = state.slotGeneration(slot);
        if (overlay != null) {
            setManagedItem(slot, EngineInternals.toNmsCopy(overlay));
            broadcastChanges();
        }
        AetherScheduler sched = resolveScheduler();
        task.whenComplete((ignored, err) -> {
            if (err != null) {
                LOGGER.warn("Guarded menu slot {} task failed for {}", slot, viewer.getUniqueId(), err);
            }
            sched.runOnEntity(viewer, () -> {
                state.unlockSlot(slot);
                if (!closed && restore != null && state.slotGeneration(slot) == expectedGen) {
                    setManagedItem(slot, EngineInternals.toNmsCopy(restore));
                    broadcastChanges();
                }
            }, () -> state.unlockSlot(slot));
        });
    }

    @Override
    public void updateTitle(Component newTitle) {
        Objects.requireNonNull(newTitle, "newTitle");
        ensureEntityThread();
        if (closed) return;
        NativeMenuSync.sendAtomicTitleUpdate(this, nmsViewer, newTitle);
        state.stampPendingBarriers(this.getStateId());
    }

    @Override
    public void broadcastChanges() {
        boolean hadPending = state.hasPendingBarriers();
        int beforeState = this.getStateId();
        super.broadcastChanges();
        if (hadPending && this.getStateId() == beforeState) sendAllDataToRemote();
        state.stampPendingBarriers(this.getStateId());
    }

    @Override
    public org.bukkit.inventory.@Nullable ItemStack stagingItem(int slot) {
        ensureEntityThread();
        return NativeMenuSlots.readStagingItem(topContainer, stagingSpecs, slot);
    }

    @Override
    public List<org.bukkit.inventory.ItemStack> drainStagingItems() {
        ensureEntityThread();
        if (!hasStagingSlots) return List.of();
        List<org.bukkit.inventory.ItemStack> drained = NativeMenuSlots.drainStagingItems(topContainer, stagingSpecs);
        if (!closed && !drained.isEmpty()) broadcastChanges();
        return drained;
    }

    AetherScheduler resolveScheduler() {
        if (scheduler == null) scheduler = AetherServiceHub.require(AetherScheduler.class);
        return scheduler;
    }

    void applySharedSlotSilent(int menuSlot, ItemStack nmsCopy) {
        if (!closed) topContainer.setItem(menuSlot, nmsCopy);
    }

    void applySharedSlotUpdate(int menuSlot, ItemStack nmsCopy) {
        if (!closed) {
            topContainer.setItem(menuSlot, nmsCopy);
            broadcastChanges();
        }
    }

    boolean moveIntoRange(ItemStack source, int startIndex, int endIndex, boolean reverse) {
        return moveItemStackTo(source, startIndex, endIndex, reverse);
    }

    @Override
    public void clicked(int slotId, int button, ContainerInput input, net.minecraft.world.entity.player.Player player) {
        if (closed) return;
        if (slotId >= 0 && slotId < topSize) {
            handleTopSlotClick(slotId, button, input, player);
            return;
        }
        if (mergedLowerCanvas && slotId >= topSize && slotId < managedSize) {
            handleLockedButtonClick(slotId, button, input);
            return;
        }
        handleLowerPlayerInventoryClick(slotId, button, input, player);
    }

    @Override
    public ItemStack quickMoveStack(net.minecraft.world.entity.player.Player player, int index) {
        if (closed || index < 0 || index >= slots.size()) return ItemStack.EMPTY;
        if (shared.isActive() && index >= topSize && !mergedLowerCanvas) return shared.shiftFromPlayerSlot(this, slots.get(index));
        return hasStagingSlots ? NativeMenuSlots.quickMoveStaging(this, slots, stagingSpecs, topSize, index) : ItemStack.EMPTY;
    }

    @Override public boolean canDragTo(Slot slot) { return slot instanceof NativeMenuSlots.StagingSlot || isLowerPlayerSlotAllowed(slot); }
    @Override public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) { return slot instanceof NativeMenuSlots.StagingSlot || isLowerPlayerSlotAllowed(slot); }

    @Override
    public void removed(net.minecraft.world.entity.player.Player player) {
        super.removed(player);
        if (closed) return;
        closed = true;
        if (asyncController != null) asyncController.invalidateAll();
        shared.detachAll();
        if (hasStagingSlots && returnStagingOnClose) NativeMenuSlots.returnAllStagingItems(viewer, topContainer, stagingSpecs, stagingOverflowHandler);
        if (mergedLowerCanvas) NativeMenuSync.restorePlayerInventoryView(nmsViewer);
        if (closeHandler != null) closeHandler.accept(viewer);
    }

    @Override
    public InventoryView getBukkitView() {
        if (bukkitView == null) bukkitView = new CraftInventoryView<>(viewer, new CraftInventory(topContainer), this);
        return bukkitView;
    }

    private void handleTopSlotClick(int slotId, int button, ContainerInput input, net.minecraft.world.entity.player.Player player) {
        if (shared.isSharedSlot(slotId)) {
            shared.handleClick(this, topContainer, slotId, button, input);
            if (!closed && input != ContainerInput.QUICK_MOVE) {
                NativeMenuSync.syncBlockedInteraction(this, topContainer, playerInventory, topSize, slotId, button, input);
            }
            return;
        }
        if (stagingSpecs[slotId] != null) {
            super.clicked(slotId, button, input, player);
            if (input == ContainerInput.SWAP && button == NativeMenuSync.OFFHAND_SWAP_BUTTON) {
                forceHeldSlotAndArmor(InteractionHand.OFF_HAND);
            }
            return;
        }
        handleLockedButtonClick(slotId, button, input);
    }

    private void handleLockedButtonClick(int slotId, int button, ContainerInput input) {
        NativeMenuState.ClickDecision decision = state.evaluateButtonClick(this.containerId, slotId, button);
        if (decision == NativeMenuState.ClickDecision.ALLOW && handlers[slotId] != null) {
            int hotbar = input == ContainerInput.SWAP ? button : -1;
            handlers[slotId].accept(new MenuClick(viewer, this, slotId, NativeMenuGeometry.mapAction(button, input), hotbar, slotId < topSize));
        }
        if (closed) return;
        if (decision == NativeMenuState.ClickDecision.STALE_STRUCTURE) sendAllDataToRemote();
        else NativeMenuSync.syncBlockedInteraction(this, topContainer, playerInventory, topSize, slotId, button, input);
    }

    private void handleLowerPlayerInventoryClick(
            int slotId, int button, ContainerInput input, net.minecraft.world.entity.player.Player player
    ) {
        if (tryDispatchPlayerInvCallback(slotId, button, input)) return;
        if (canForwardLowerClick(slotId, input)) {
            super.clicked(slotId, button, input, player);
            return;
        }
        NativeMenuSync.syncBlockedInteraction(this, topContainer, playerInventory, topSize, slotId, button, input);
    }

    private boolean tryDispatchPlayerInvCallback(int slotId, int button, ContainerInput input) {
        if (playerInvClickHandler == null || mergedLowerCanvas || slotId < topSize || slotId >= slots.size()) return false;
        if (state.allowThrottledClick()) {
            int hotbar = input == ContainerInput.SWAP ? button : -1;
            int index = slots.get(slotId).getContainerSlot();
            playerInvClickHandler.accept(new MenuClick(viewer, this, index, NativeMenuGeometry.mapAction(button, input), hotbar, false));
        }
        if (!closed) NativeMenuSync.syncBlockedInteraction(this, topContainer, playerInventory, topSize, slotId, button, input);
        return true;
    }

    private boolean canForwardLowerClick(int slotId, ContainerInput input) {
        return !mergedLowerCanvas && (allowPlayerInventory || hasStagingSlots || shared.isActive()) && isAllowedNonTopClick(slotId, input);
    }

    private boolean isLowerPlayerSlotAllowed(Slot slot) {
        return !mergedLowerCanvas && slot.container == playerInventory && (allowPlayerInventory || hasStagingSlots || shared.isActive());
    }

    private void setManagedItem(int slot, ItemStack item) {
        if (slot < topSize) topContainer.setItem(slot, item);
        else if (lowerCanvas != null) lowerCanvas.setItem(slot - topSize, item);
    }
    private void checkManagedSlot(int slot) {
        if (slot < 0 || slot >= managedSize) {
            throw new IndexOutOfBoundsException("Slot " + slot + " out of bounds for managed size " + managedSize);
        }
    }

    private boolean isMutableButtonSlot(int slot) { return slot >= topSize || (stagingSpecs[slot] == null && !shared.isSharedSlot(slot)); }
    private boolean isAllowedNonTopClick(int slotId, ContainerInput input) {
        return slotId == SLOT_CLICKED_OUTSIDE ? (input == ContainerInput.PICKUP || input == ContainerInput.QUICK_CRAFT)
                : (slotId >= topSize && slotId < slots.size() && input != ContainerInput.CLONE);
    }

    private AsyncSlotController requireAsyncController() { return asyncController != null ? asyncController : (asyncController = new AsyncSlotController(this, resolveScheduler())); }
    private void ensureEntityThread() { TickThread.ensureTickThread(nmsViewer, "Cannot mutate MenuSession off entity tick thread"); }
}
