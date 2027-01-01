package com.aether.engine.item;

import net.minecraft.world.Container;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.entity.ContainerUser;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import org.bukkit.Location;
import org.bukkit.craftbukkit.entity.CraftHumanEntity;
import org.bukkit.entity.HumanEntity;
import org.bukkit.inventory.InventoryHolder;

import java.util.List;

/** 同一份真实槽位的可信访问。原版菜单仍使用原实体的距离、查看者及开关箱生命周期。 */
final class ContainerStock implements Container {
    private final BaseContainerBlockEntity block;
    private final ControlledContainer owner;

    <T extends BaseContainerBlockEntity & ControlledContainer> ContainerStock(T block) {
        this.block = block;
        this.owner = block;
    }

    BaseContainerBlockEntity origin() { return block; }

    @Override public ItemStack getItem(int slot) { return owner.stockItems().get(slot); }

    @Override public boolean canPlaceItem(int slot, ItemStack item) { return owner.acceptsStock(item); }

    @Override public void setItem(int slot, ItemStack item) {
        if (!item.isEmpty() && !owner.acceptsStock(item)) throw new IllegalArgumentException("Forbidden container content");
        item.limitSize(getMaxStackSize(item));
        owner.stockItems().set(slot, item);
        setChanged();
    }

    @Override public ItemStack removeItem(int slot, int amount) {
        var taken = ContainerHelper.removeItem(owner.stockItems(), slot, amount);
        if (!taken.isEmpty()) setChanged();
        return taken;
    }

    @Override public ItemStack removeItemNoUpdate(int slot) {
        return ContainerHelper.takeItem(owner.stockItems(), slot);
    }

    @Override public void clearContent() {
        var slots = owner.stockItems();
        for (int i = 0; i < slots.size(); i++) slots.set(i, ItemStack.EMPTY);
        setChanged();
    }

    @Override public int getContainerSize() { return block.getContainerSize(); }
    @Override public boolean isEmpty() { return block.isEmpty(); }
    @Override public void setChanged() { block.setChanged(); }
    @Override public boolean stillValid(Player player) { return block.stillValid(player); }
    @Override public int getMaxStackSize() { return owner.stockLimit(); }
    @Override public void setMaxStackSize(int size) { block.setMaxStackSize(size); }
    @Override public List<ItemStack> getContents() { return owner.stockItems(); }
    @Override public void startOpen(ContainerUser user) { block.startOpen(user); }
    @Override public void stopOpen(ContainerUser user) { block.stopOpen(user); }
    @Override public void onOpen(CraftHumanEntity player) { block.onOpen(player); }
    @Override public void onClose(CraftHumanEntity player) { block.onClose(player); }
    @Override public List<HumanEntity> getViewers() { return block.getViewers(); }
    @Override public InventoryHolder getOwner() { return block.getOwner(); }
    @Override public Location getLocation() { return block.getLocation(); }
}
