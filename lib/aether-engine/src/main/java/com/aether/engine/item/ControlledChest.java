package com.aether.engine.item;

import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 双箱的 CompoundContainer 不转发 canTakeItem。禁止输出时对外只暴露可写的空槽，
 * 可信调用者通过 stock 直接读写同一个原版 Items 列表。
 */
class ControlledChest extends ChestBlockEntity implements ControlledContainer {
    private ContainerPolicy policy;
    private int insertionLimit;
    private int insertionSlot;
    private @org.jspecify.annotations.Nullable BlockPos joining;
    private @org.jspecify.annotations.Nullable Runnable joined;
    final Container stock = new ContainerStock(this);

    @Override public Container stock() { return stock; }
    @Override public int stockLimit() { return super.getMaxStackSize(); }

    ControlledChest(BlockEntityType<?> type, BlockPos pos, BlockState state, ContainerPolicy policy) {
        super(type, pos, state);
        this.policy = policy;
    }

    @Override public ContainerPolicy policy() { return policy; }

    @Override public void bind(ContainerPolicy next) {
        if (policy != next) {
            joining = null;
            joined = null;
        }
        policy = next;
        insertionLimit = 0;
    }

    // Paper 先派发放置事件，提交新方块实体后才由相邻更新把原箱改成双箱。
    void whenJoined(BlockPos expected, Runnable action) {
        joining = expected;
        joined = action;
        confirmPair(getBlockState());
    }

    @SuppressWarnings("deprecation") // 26.3 LevelChunk 通过此覆写通知原实体，不主动改写世界方块。
    @Override public void setBlockState(BlockState state) {
        super.setBlockState(state);
        confirmPair(state);
    }

    protected void confirmPair(BlockState state) {
        if (joined == null || state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return;
        var callback = joined;
        var expected = joining;
        joined = null;
        joining = null;
        if (getBlockPos().relative(ChestBlock.getConnectedDirection(state)).equals(expected)) callback.run();
    }

    @Override public ItemStack getItem(int slot) {
        insertionLimit = 0;
        return policy.flow().supplies ? super.getItem(slot) : ItemStack.EMPTY;
    }

    @Override public boolean canPlaceItem(int slot, ItemStack incoming) {
        insertionLimit = 0;
        var flow = policy.flow();
        if (!flow.accepts || incoming.isEmpty()) return false;
        if (flow.supplies) return true;
        var current = super.getItem(slot);
        if (!current.isEmpty() && !ItemStack.isSameItemSameComponents(current, incoming)) return false;
        int space = Math.min(super.getMaxStackSize(), incoming.getMaxStackSize()) - current.getCount();
        if (space <= 0) return false;
        // Paper 26.3 在同一区域调用栈内用目标上限 split，余量会继续试下一槽，最后留在源漏斗。
        insertionSlot = slot;
        insertionLimit = space;
        return true;
    }

    @Override public int getMaxStackSize() {
        return insertionLimit == 0 ? super.getMaxStackSize() : insertionLimit;
    }

    @Override public void setItem(int slot, ItemStack item) {
        int limit = insertionLimit;
        insertionLimit = 0;
        if (limit == 0) {
            if (policy.flow().supplies) super.setItem(slot, item);
            return;
        }
        var current = super.getItem(slot);
        if (slot != insertionSlot || item.getCount() > limit || (!current.isEmpty() && !ItemStack.isSameItemSameComponents(current, item))) {
            throw new IllegalStateException("Invalid native chest insertion");
        }
        if (current.isEmpty()) super.setItem(slot, item);
        else {
            current.grow(item.getCount());
            setChanged();
        }
    }

    @Override public ItemStack removeItem(int slot, int count) {
        return policy.flow().supplies ? super.removeItem(slot, count) : ItemStack.EMPTY;
    }

    @Override public ItemStack removeItemNoUpdate(int slot) {
        return policy.flow().supplies ? super.removeItemNoUpdate(slot) : ItemStack.EMPTY;
    }

}
