package com.aether.engine.ui;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import org.bukkit.craftbukkit.inventory.CraftInventory;
import org.bukkit.craftbukkit.inventory.CraftInventoryView;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryView;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;

/**
 * Package-private pure NMS {@link AbstractContainerMenu} backing {@link MenuScreen}.
 * Intercepts all clicks directly at the menu protocol boundary to prevent item duplication,
 * shift-click leaks, and global Bukkit {@code InventoryClickEvent} fan-out overhead.
 */
@TickThreadOnly
final class NativeContainerMenu extends AbstractContainerMenu implements MenuSession {

    private final net.minecraft.world.entity.player.Player nmsViewer;
    private final Player viewer;
    private final int topSize;
    private final SimpleContainer topContainer;
    private final @Nullable Consumer<MenuClick>[] handlers;
    private final @Nullable Consumer<Player> closeHandler;
    private final boolean allowPlayerInventory;
    private @Nullable CraftInventoryView<NativeContainerMenu, CraftInventory> bukkitView;
    private boolean closed;

    NativeContainerMenu(
            int syncId,
            Inventory playerInventory,
            int rows,
            org.bukkit.inventory.@Nullable ItemStack[] initialItems,
            @Nullable Consumer<MenuClick>[] handlers,
            @Nullable Consumer<Player> closeHandler,
            boolean allowPlayerInventory
    ) {
        super(menuTypeForRows(rows), syncId);
        this.nmsViewer = playerInventory.player;
        this.viewer = (Player) playerInventory.player.getBukkitEntity();
        this.topSize = rows * 9;
        this.topContainer = new SimpleContainer(topSize);
        this.handlers = handlers;
        this.closeHandler = closeHandler;
        this.allowPlayerInventory = allowPlayerInventory;

        for (int i = 0; i < topSize; i++) {
            org.bukkit.inventory.ItemStack item = initialItems[i];
            if (item != null && !item.isEmpty()) {
                topContainer.setItem(i, CraftItemStack.asNMSCopy(item));
            }
            addSlot(new LockedSlot(topContainer, i, 8 + (i % 9) * 18, 18 + (i / 9) * 18));
        }
        addStandardInventorySlots(playerInventory, 8, 103 + (rows - 4) * 18);
    }

    @Override
    public Player viewer() {
        return viewer;
    }

    @Override
    public int size() {
        return topSize;
    }

    @Override
    public void updateSlot(int slot, org.bukkit.inventory.@Nullable ItemStack item) {
        TickThread.ensureTickThread(nmsViewer, "Cannot mutate MenuSession off entity tick thread");
        if (closed || slot < 0 || slot >= topSize) {
            return;
        }
        ItemStack nms = (item == null || item.isEmpty()) ? ItemStack.EMPTY : CraftItemStack.asNMSCopy(item);
        topContainer.setItem(slot, nms);
    }

    @Override
    public void clearSlot(int slot) {
        updateSlot(slot, null);
    }

    @Override
    public void close() {
        viewer.closeInventory();
    }

    @Override
    public void clicked(int slotId, int button, ContainerInput input, net.minecraft.world.entity.player.Player player) {
        if (slotId >= 0 && slotId < topSize) {
            dispatchTopClick(slotId, button, input);
            if (!closed) {
                sendAllDataToRemote();
            }
            return;
        }
        if (allowPlayerInventory && slotId >= topSize && slotId < slots.size() && isSafePlayerInventoryInput(input)) {
            super.clicked(slotId, button, input, player);
            return;
        }
        if (!closed) {
            sendAllDataToRemote();
        }
    }

    @Override
    public ItemStack quickMoveStack(net.minecraft.world.entity.player.Player player, int index) {
        return ItemStack.EMPTY;
    }

    @Override
    public boolean stillValid(net.minecraft.world.entity.player.Player player) {
        return true;
    }

    @Override
    public void removed(net.minecraft.world.entity.player.Player player) {
        super.removed(player);
        if (!closed) {
            closed = true;
            if (closeHandler != null) {
                closeHandler.accept(viewer);
            }
        }
    }

    @Override
    public InventoryView getBukkitView() {
        if (bukkitView == null) {
            bukkitView = new CraftInventoryView<>(viewer, new CraftInventory(topContainer), this);
        }
        return bukkitView;
    }

    private void dispatchTopClick(int slotId, int button, ContainerInput input) {
        Consumer<MenuClick> handler = handlers[slotId];
        if (handler == null) {
            return;
        }
        MenuClick.Action action = mapAction(button, input);
        int hotbar = input == ContainerInput.SWAP ? button : -1;
        handler.accept(new MenuClick(viewer, this, slotId, action, hotbar, true));
    }

    private static boolean isSafePlayerInventoryInput(ContainerInput input) {
        return input == ContainerInput.PICKUP || input == ContainerInput.SWAP || input == ContainerInput.THROW;
    }

    private static MenuClick.Action mapAction(int button, ContainerInput input) {
        return switch (input) {
            case PICKUP -> button == 1 ? MenuClick.Action.RIGHT : MenuClick.Action.LEFT;
            case QUICK_MOVE -> button == 1 ? MenuClick.Action.SHIFT_RIGHT : MenuClick.Action.SHIFT_LEFT;
            case CLONE -> MenuClick.Action.MIDDLE;
            case SWAP -> MenuClick.Action.HOTBAR_SWAP;
            case THROW -> MenuClick.Action.DROP;
            case PICKUP_ALL -> MenuClick.Action.DOUBLE_CLICK;
            default -> MenuClick.Action.OTHER;
        };
    }

    private static MenuType<ChestMenu> menuTypeForRows(int rows) {
        return switch (rows) {
            case 1 -> MenuType.GENERIC_9x1;
            case 2 -> MenuType.GENERIC_9x2;
            case 3 -> MenuType.GENERIC_9x3;
            case 4 -> MenuType.GENERIC_9x4;
            case 5 -> MenuType.GENERIC_9x5;
            case 6 -> MenuType.GENERIC_9x6;
            default -> throw new IllegalArgumentException("Menu rows must be 1..6: " + rows);
        };
    }

    private static final class LockedSlot extends Slot {
        private LockedSlot(SimpleContainer container, int slot, int x, int y) {
            super(container, slot, x, y);
        }

        @Override public boolean mayPlace(ItemStack stack) { return false; }
        @Override public boolean mayPickup(net.minecraft.world.entity.player.Player player) { return false; }
    }
}
