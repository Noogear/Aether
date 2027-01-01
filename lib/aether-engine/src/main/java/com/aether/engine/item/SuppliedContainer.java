package com.aether.engine.item;

import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.NonNullList;
import ca.spottedleaf.moonrise.common.util.TickThread;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 仅自定义提供者使用这些实体。原版序列化始终访问实体私有的空 Items，
 * 自动化读写 getItems() 和授权界面共享外部槽位。原生路径没有提供者分支。
 */
interface SuppliedContainer extends ControlledContainer {
    ProviderSlots slots();
    void mount(ProviderSlots slots);

    @Override default ProviderSlots stockItems() { return slots(); }
    @Override default int[] getSlotsForFace(Direction side) { return slots().indices; }

    static BaseContainerBlockEntity attach(BaseContainerBlockEntity original, ContainerPolicy policy,
                                           Container source, HolderLookup.Provider registry) {
        for (var item : original.getContents()) {
            if (!item.isEmpty()) throw new IllegalStateException("Empty the physical container before linking inventory");
        }
        validatePartner(original, policy, source);
        var mapped = ProviderSlots.bind(source, original.getBlockState());
        var replacement = create(original, policy);
        NativeContainers.copy(original, replacement, registry);
        ((SuppliedContainer) replacement).mount(mapped);
        replacement.setMaxStackSize(source.getMaxStackSize());
        return replacement;
    }

    private static BaseContainerBlockEntity create(BaseContainerBlockEntity raw, ContainerPolicy policy) {
        var type = raw.getClass();
        if (type == ChestBlockEntity.class || type == TrappedChestBlockEntity.class || raw instanceof ControlledChest) {
            return new LinkedChest(raw, policy);
        }
        if (type == BarrelBlockEntity.class || raw instanceof NativeContainers.Barrel) return new LinkedBarrel(raw, policy);
        if (type == ShulkerBoxBlockEntity.class || raw instanceof NativeContainers.Shulker) return new LinkedShulker(raw, policy);
        throw new IllegalArgumentException("Unsupported custom inventory holder " + type.getName());
    }

    private static void validatePartner(BaseContainerBlockEntity block, ContainerPolicy policy, Container source) {
        var level = block.getLevel();
        var state = block.getBlockState();
        if (level == null || !(block instanceof ChestBlockEntity) || state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return;
        var other = block.getBlockPos().relative(ChestBlock.getConnectedDirection(state));
        TickThread.ensureTickThread(level, other, "Custom inventory requires a single owning region");
        if (!level.hasChunkAt(other)) return;
        if (level.getBlockEntity(other) instanceof ControlledContainer peer && peer.policy() == policy) {
            requireSource(peer, source);
        }
    }

    static void requireSource(Container peer, Container source) {
        if (!(peer instanceof SuppliedContainer linked) || linked.slots().source != source) {
            throw new IllegalStateException("The two chest halves must bind the same inventory");
        }
    }

}

final class LinkedChest extends ControlledChest implements SuppliedContainer {
    private ProviderSlots slots;

    LinkedChest(BaseContainerBlockEntity raw, ContainerPolicy policy) {
        super(raw.getType(), raw.getBlockPos(), raw.getBlockState(), policy);
    }

    @Override public ProviderSlots slots() { return slots; }
    @Override public void mount(ProviderSlots value) { slots = value; }
    @Override public int getContainerSize() { return slots == null ? super.getContainerSize() : slots.size(); }
    @Override protected NonNullList<ItemStack> getItems() { return slots; }

    @Override protected void confirmPair(BlockState state) {
        if (slots != null && slots.layout != state.getValue(ChestBlock.TYPE)) slots = ProviderSlots.bind(slots.source, state);
        super.confirmPair(state);
    }
}

final class LinkedBarrel extends NativeContainers.Barrel implements SuppliedContainer {
    private ProviderSlots slots;

    LinkedBarrel(BaseContainerBlockEntity raw, ContainerPolicy policy) {
        super(raw.getBlockPos(), raw.getBlockState(), policy);
    }

    @Override public ProviderSlots slots() { return slots; }
    @Override public void mount(ProviderSlots value) { slots = value; }
    @Override public int getContainerSize() { return slots == null ? super.getContainerSize() : slots.size(); }
    @Override protected NonNullList<ItemStack> getItems() { return slots; }
}

final class LinkedShulker extends NativeContainers.Shulker implements SuppliedContainer {
    private ProviderSlots slots;

    LinkedShulker(BaseContainerBlockEntity raw, ContainerPolicy policy) {
        super(raw.getBlockPos(), raw.getBlockState(), policy);
    }

    @Override public ProviderSlots slots() { return slots; }
    @Override public void mount(ProviderSlots value) { slots = value; }
    @Override public int getContainerSize() { return slots == null ? super.getContainerSize() : slots.size(); }
    @Override protected NonNullList<ItemStack> getItems() { return slots; }
    @Override public int[] getSlotsForFace(Direction side) { return slots.indices; }
}
