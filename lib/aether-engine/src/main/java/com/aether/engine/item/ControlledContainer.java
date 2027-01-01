package com.aether.engine.item;

import net.minecraft.core.Direction;
import net.minecraft.world.Container;
import net.minecraft.world.WorldlyContainer;
import net.minecraft.world.item.ItemStack;

/** 保留原版类型、序列化与方块行为，仅对自动化访问施加策略。 */
interface ControlledContainer extends WorldlyContainer {
    ContainerPolicy policy();
    Container stock();

    default boolean acceptsStock(ItemStack item) { return true; }
    default int stockLimit() { return getMaxStackSize(); }
    default java.util.List<ItemStack> stockItems() { return getContents(); }
    void bind(ContainerPolicy policy);

    @Override default boolean canTakeItem(Container destination, int slot, ItemStack item) {
        return policy().flow().supplies;
    }

    @Override default boolean canTakeItemThroughFace(int slot, ItemStack item, Direction side) {
        return policy().flow().supplies;
    }

    @Override default boolean canPlaceItemThroughFace(int slot, ItemStack item, Direction side) {
        return policy().flow().accepts;
    }

    @Override default boolean canPlaceItem(int slot, ItemStack item) { return policy().flow().accepts; }

    @Override default int[] getSlotsForFace(Direction side) { return Slots.ALL; }

    final class Slots {
        private Slots() {}
        private static final int[] ALL = java.util.stream.IntStream.range(0, 27).toArray();
    }
}
