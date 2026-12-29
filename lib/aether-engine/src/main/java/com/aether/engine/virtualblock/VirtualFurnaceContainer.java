package com.aether.engine.virtualblock;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import io.papermc.paper.adventure.PaperAdventure;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.BlastFurnaceMenu;
import net.minecraft.world.inventory.ContainerData;
import net.minecraft.world.inventory.FurnaceMenu;
import net.minecraft.world.inventory.SmokerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import org.bukkit.Location;
import org.bukkit.inventory.InventoryHolder;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Detached {@link AbstractFurnaceBlockEntity} bridge and native menu opener backing
 * {@link VirtualFurnace}. Satisfies Paper's {@code CraftInventoryFurnace} cast and
 * {@code FurnaceResultSlot} experience payout on both normal and shift-click withdrawals without
 * attaching to any world chunk.
 */
@TickThreadOnly
final class VirtualFurnaceContainer extends AbstractFurnaceBlockEntity {

    private final VirtualFurnace furnace;

    VirtualFurnaceContainer(VirtualFurnace furnace, BlockPos pos) {
        super(
                VirtualFurnaceEngine.blockEntityType(furnace.kind),
                pos,
                VirtualFurnaceEngine.defaultFurnaceBlockState(furnace.kind),
                VirtualFurnaceEngine.recipeType(furnace.kind)
        );
        this.furnace = furnace;
    }

    @Override
    protected Component getDefaultName() {
        return Component.empty();
    }

    @Override
    protected AbstractContainerMenu createMenu(int syncId, Inventory playerInventory) {
        throw new UnsupportedOperationException("Menus are created via VirtualFurnaceContainer.openMenu");
    }

    @Override
    public @Nullable InventoryHolder getOwner() {
        return null;
    }

    @Override
    public @Nullable InventoryHolder getOwner(boolean useSnapshot) {
        return null;
    }

    @Override
    public @Nullable Location getLocation() {
        return null;
    }

    @Override
    public int getContainerSize() {
        return VirtualFurnace.SLOT_COUNT;
    }

    @Override
    public boolean isEmpty() {
        return furnace.isEmpty();
    }

    @Override
    protected NonNullList<ItemStack> getItems() {
        return furnace.slots;
    }

    @Override
    public List<ItemStack> getContents() {
        return furnace.slots;
    }

    @Override
    public void setChanged() {
        furnace.fireChanged();
    }

    @Override
    public boolean stillValid(Player player) {
        return !furnace.frozen;
    }

    @Override
    protected void setItems(NonNullList<ItemStack> items) {
        furnace.lock.lock();
        try {
            if (furnace.frozen) return;
            for (int i = 0; i < VirtualFurnace.SLOT_COUNT; i++) {
                furnace.slots.set(i, i < items.size() ? items.get(i) : ItemStack.EMPTY);
            }
        } finally {
            furnace.lock.unlock();
        }
    }

    @Override
    public ItemStack getItem(int slot) {
        furnace.lock.lock();
        try {
            return furnace.slots.get(slot);
        } finally {
            furnace.lock.unlock();
        }
    }

    @Override
    public ItemStack removeItem(int slot, int amount) {
        ItemStack taken;
        furnace.lock.lock();
        try {
            if (furnace.frozen) return ItemStack.EMPTY;
            taken = ContainerHelper.removeItem(furnace.slots, slot, amount);
        } finally {
            furnace.lock.unlock();
        }
        if (!taken.isEmpty()) furnace.fireChanged();
        return taken;
    }

    @Override
    public ItemStack removeItemNoUpdate(int slot) {
        furnace.lock.lock();
        try {
            if (furnace.frozen) return ItemStack.EMPTY;
            ItemStack taken = furnace.slots.get(slot);
            furnace.slots.set(slot, ItemStack.EMPTY);
            return taken;
        } finally {
            furnace.lock.unlock();
        }
    }

    @Override
    public void setItem(int slot, ItemStack stack) {
        boolean updated = false;
        furnace.lock.lock();
        try {
            if (furnace.frozen) return;
            ItemStack prev = furnace.slots.get(slot);
            boolean sameInput = slot == VirtualFurnace.SLOT_INPUT
                    && !stack.isEmpty() && ItemStack.isSameItemSameComponents(prev, stack);
            furnace.slots.set(slot, stack);
            if (slot == VirtualFurnace.SLOT_INPUT && !sameInput) furnace.cookingTimer = 0;
            updated = true;
        } finally {
            furnace.lock.unlock();
        }
        if (updated) furnace.fireChanged();
    }

    @Override
    public void clearContent() {
        furnace.lock.lock();
        try {
            for (int i = 0; i < VirtualFurnace.SLOT_COUNT; i++) {
                furnace.slots.set(i, ItemStack.EMPTY);
            }
        } finally {
            furnace.lock.unlock();
        }
    }

    @Override
    public void awardUsedRecipesAndPopExperience(ServerPlayer player, ItemStack stack, int amount) {
        int exp;
        furnace.lock.lock();
        try {
            exp = furnace.consumeIntegerExpLocked(false);
        } finally {
            furnace.lock.unlock();
        }
        if (exp > 0) {
            VirtualFurnaceEngine.awardExperienceDirect(player, exp);
            furnace.fireChanged();
        }
    }

    static void openMenu(
            VirtualFurnace furnace, ServerPlayer nmsPlayer, ServerLevel level, BlockPos pos,
            net.kyori.adventure.text.Component title, BooleanSupplier stageValid,
            Consumer<Boolean> onLitChanged, Runnable onClose
    ) {
        furnace.catchUpOnServer(level, pos, onLitChanged);
        Container container = new VirtualFurnaceContainer(furnace, pos);
        ContainerData data = containerData(furnace);
        BooleanSupplier valid = () -> !furnace.frozen
                && nmsPlayer.level() == level
                && nmsPlayer.isWithinBlockInteractionRange(pos, 1.0D)
                && stageValid.getAsBoolean();
        Runnable tick = () -> furnace.catchUpOnServer(level, pos, onLitChanged);
        Runnable close = () -> {
            furnace.detachViewer(nmsPlayer);
            onClose.run();
        };
        furnace.attachViewer(nmsPlayer);
        var opened = nmsPlayer.openMenu(new SimpleMenuProvider(
                (syncId, inv, p) -> createMenu(furnace.kind, syncId, inv, container, data, valid, tick, close),
                PaperAdventure.asVanilla(title)
        ));
        if (opened.isEmpty()) furnace.detachViewer(nmsPlayer);
    }

    static ContainerData containerData(VirtualFurnace furnace) {
        return new ContainerData() {
            @Override
            public int get(int index) {
                furnace.lock.lock();
                try {
                    return switch (index) {
                        case 0 -> furnace.litTimeRemaining;
                        case 1 -> furnace.litTotalTime;
                        case 2 -> furnace.cookingTimer;
                        case 3 -> furnace.cookingTotalTime;
                        default -> 0;
                    };
                } finally {
                    furnace.lock.unlock();
                }
            }

            @Override
            public void set(int index, int value) {}

            @Override
            public int getCount() {
                return 4;
            }
        };
    }

    private static AbstractFurnaceMenu createMenu(
            VirtualFurnaceKind kind, int syncId, Inventory inv, Container container, ContainerData data,
            BooleanSupplier valid, Runnable tick, Runnable onClose
    ) {
        return switch (kind) {
            case FURNACE -> createStandardMenu(syncId, inv, container, data, valid, tick, onClose);
            case BLAST_FURNACE -> createBlastMenu(syncId, inv, container, data, valid, tick, onClose);
            case SMOKER -> createSmokerMenu(syncId, inv, container, data, valid, tick, onClose);
        };
    }

    private static AbstractFurnaceMenu createStandardMenu(
            int syncId, Inventory inv, Container c, ContainerData d, BooleanSupplier v, Runnable t, Runnable close
    ) {
        return new FurnaceMenu(syncId, inv, c, d) {
            @Override
            public boolean stillValid(Player p) {
                return v.getAsBoolean();
            }

            @Override
            public void broadcastChanges() {
                t.run();
                super.broadcastChanges();
            }

            @Override
            public void removed(Player p) {
                super.removed(p);
                close.run();
            }
        };
    }

    private static AbstractFurnaceMenu createBlastMenu(
            int syncId, Inventory inv, Container c, ContainerData d, BooleanSupplier v, Runnable t, Runnable close
    ) {
        return new BlastFurnaceMenu(syncId, inv, c, d) {
            @Override
            public boolean stillValid(Player p) {
                return v.getAsBoolean();
            }

            @Override
            public void broadcastChanges() {
                t.run();
                super.broadcastChanges();
            }

            @Override
            public void removed(Player p) {
                super.removed(p);
                close.run();
            }
        };
    }

    private static AbstractFurnaceMenu createSmokerMenu(
            int syncId, Inventory inv, Container c, ContainerData d, BooleanSupplier v, Runnable t, Runnable close
    ) {
        return new SmokerMenu(syncId, inv, c, d) {
            @Override
            public boolean stillValid(Player p) {
                return v.getAsBoolean();
            }

            @Override
            public void broadcastChanges() {
                t.run();
                super.broadcastChanges();
            }

            @Override
            public void removed(Player p) {
                super.removed(p);
                close.run();
            }
        };
    }
}
