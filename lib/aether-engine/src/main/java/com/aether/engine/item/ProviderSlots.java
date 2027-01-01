package com.aether.engine.item;

import net.minecraft.core.NonNullList;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import org.bukkit.craftbukkit.inventory.CraftInventoryCustom;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;

import java.util.List;

/** 挂载期确定原版槽序及面向漏斗的槽号，传输时直接使用原生列表，不扫描或复制库存。 */
final class ProviderSlots extends NonNullList<ItemStack> {
    final ChestType layout;
    final Container source;
    final int[] indices;

    static Container resolve(Inventory inventory) {
        if (!(inventory instanceof CraftInventoryCustom custom) || inventory.getType() != InventoryType.CHEST) {
            throw new IllegalArgumentException("Expected a region-owned Bukkit custom chest inventory");
        }
        var source = custom.getInventory();
        if (!(source.getContents() instanceof NonNullList<?>) || source.getContainerSize() != source.getContents().size()) {
            throw new IllegalArgumentException("Provider must expose live native slots");
        }
        return source;
    }

    static ProviderSlots bind(Container source, BlockState state) {
        var type = state.getBlock() instanceof ChestBlock ? state.getValue(ChestBlock.TYPE) : ChestType.SINGLE;
        int size = source.getContainerSize();
        if (size <= 0 || (size < 2 && type != ChestType.SINGLE)) throw new IllegalArgumentException("Empty inventory");
        // ChestBlock#getBlockType 将 RIGHT 放在 CompoundContainer 的第一段。
        int middle = (size + 1) / 2;
        int start = type == ChestType.LEFT ? middle : 0;
        int end = type == ChestType.RIGHT ? middle : size;
        return new ProviderSlots(type, source, source.getContents().subList(start, end));
    }

    private ProviderSlots(ChestType layout, Container source, List<ItemStack> slots) {
        super(slots, ItemStack.EMPTY);
        this.layout = layout;
        this.source = source;
        indices = new int[slots.size()];
        for (int i = 0; i < indices.length; i++) indices[i] = i;
    }
}
