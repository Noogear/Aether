package com.aether.engine.item;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import org.bukkit.block.Block;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.craftbukkit.inventory.CraftInventory;
import org.bukkit.inventory.Inventory;

/** 在区域线程接管原版容器。保留原版注册 ID，区块存档无需自定义解码器。 */
@RegionThreadOnly
public final class NativeContainers {
    private NativeContainers() {}

    /** 物品和业务版本使用同一方块实体的序列化周期。仅持有当前策略的调用方可以读写。 */
    public static @org.jspecify.annotations.Nullable String checkpoint(Block block, ContainerPolicy policy,
            org.bukkit.NamespacedKey key, @org.jspecify.annotations.Nullable String write) {
        var part = (CraftBlock) block;
        var level = part.getCraftWorld().getHandle();
        TickThread.ensureTickThread(level, part.getPosition(), "Container checkpoint outside owning region");
        var entity = level.getBlockEntity(part.getPosition());
        if (!(entity instanceof ControlledContainer owned) || owned.policy() != policy) {
            throw new IllegalStateException("Stale checkpoint owner");
        }
        var type = org.bukkit.persistence.PersistentDataType.STRING;
        if (write != null) {
            entity.persistentDataContainer.set(key, type, write);
            entity.setChanged();
        }
        return entity.persistentDataContainer.get(key, type);
    }

    /** 取得未被玩家打开的真实容器。双箱按原版槽序解析，拒绝未加载、跨区域和缺少半箱的组合。 */
    public static Inventory physical(Block block) {
        return new CraftInventory(java.util.Objects.requireNonNull(resolve(block, true)));
    }

    private static @org.jspecify.annotations.Nullable Container resolve(Block block, boolean exclusive) {
        var craft = (CraftBlock) block;
        var level = craft.getCraftWorld().getHandle();
        var pos = craft.getPosition();
        TickThread.ensureTickThread(level, pos, "Reading physical storage requires its owning region");
        var state = level.getBlockState(pos);
        if (state.getBlock() instanceof ChestBlock chest) {
            boolean single = state.getValue(ChestBlock.TYPE) == ChestType.SINGLE;
            if (!single) {
                var partner = pos.relative(ChestBlock.getConnectedDirection(state));
                TickThread.ensureTickThread(level, partner, "Reading both halves requires their owning region");
                if (!level.hasChunkAt(partner)) throw new IllegalStateException("Unloaded partner");
            }
            var inventory = ChestBlock.getContainer(chest, state, level, pos, exclusive);
            if (!exclusive && inventory == null) return null;
            if (single && inventory instanceof ChestBlockEntity half) {
                if (exclusive) requireIdle(half);
            } else if (!single && inventory instanceof CompoundContainer pair) {
                if (exclusive) {
                    requireIdle(pair.container1);
                    requireIdle(pair.container2);
                }
            } else throw new IllegalStateException("Incomplete chest at " + pos);
            return inventory;
        }
        var current = level.getBlockEntity(pos);
        if (current instanceof BarrelBlockEntity || current instanceof ShulkerBoxBlockEntity) {
            var storage = (Container) current;
            if (exclusive) requireIdle(storage);
            return storage;
        }
        throw new IllegalArgumentException("Unsupported storage " + pos);
    }

    /** 已授权的实时槽位视图。普通方块快照始终不能借此打开自动化视图。 */
    public static boolean trustedView(Inventory inventory) {
        if (!(inventory instanceof CraftInventory craft)) return false;
        var source = craft.getInventory();
        if (source instanceof CompoundContainer pair) {
            return pair.container1 instanceof ContainerStock && pair.container2 instanceof ContainerStock;
        }
        return source instanceof ContainerStock;
    }

    /** 用原版菜单显示真实库存，禁止输出的箱子也能由玩家正常取放。 */
    public static boolean open(org.bukkit.entity.Player player, Block block, ContainerPolicy policy) {
        var viewer = ((org.bukkit.craftbukkit.entity.CraftPlayer) player).getHandle();
        TickThread.ensureTickThread(viewer, "Container menu requires its viewer thread");
        var source = resolve(block, false);
        return source != null && ContainerMenus.open(viewer, source, nativeStock(source, policy));
    }

    private static void requireIdle(Container storage) {
        if (!storage.getViewers().isEmpty()) throw new IllegalStateException("Storage already open");
    }

    /** 绑定已加载的一个物理方块。双箱的两端必须使用同一个策略对象。 */
    public static void install(Block block, InventoryProvider provider, ContainerPolicy policy) {
        var craft = (CraftBlock) block;
        var level = craft.getCraftWorld().getHandle();
        var pos = craft.getPosition();
        TickThread.ensureTickThread(level, pos, "Container binding requires its owning region");
        var current = level.getBlockEntity(pos);
        if (!(current instanceof RandomizableContainerBlockEntity original) || original.getLootTable() != null) {
            throw new IllegalStateException("Expected initialized physical storage at " + pos);
        }
        if (current instanceof ControlledContainer owned && owned.policy() == policy) return;
        if (current instanceof ControlledContainer) closeViewers(original);
        if (provider == InventoryProvider.Vanilla.INSTANCE && current instanceof ControlledContainer owned
                && !(current instanceof SuppliedContainer)) {
            owned.bind(policy);
            return;
        }
        var replacement = provider instanceof InventoryProvider.Custom custom
                ? SuppliedContainer.attach(original, policy, ProviderSlots.resolve(custom.resolve(block)), level.registryAccess())
                : restorePhysical(original, policy, level.registryAccess());
        level.setBlockEntity(replacement);
        replacement.setChanged();
    }

    /** 只在指定的新半箱真正与原箱配对时执行，避免在放置事件阶段替换尚未提交的实体。 */
    public static void whenJoined(Block anchor, Block placed, ContainerPolicy policy, Runnable action) {
        var craft = (CraftBlock) anchor;
        var level = craft.getCraftWorld().getHandle();
        var pos = craft.getPosition();
        TickThread.ensureTickThread(level, pos, "Chest expansion requires its owning region");
        if (!(level.getBlockEntity(pos) instanceof ControlledChest chest) || chest.policy() != policy) {
            throw new IllegalStateException("Unbound chest " + pos);
        }
        chest.whenJoined(((CraftBlock) placed).getPosition(), action);
    }

    /** 解绑只影响本次绑定的实体，旧任务不得覆盖同坐标的新方块。 */
    public static void release(Block block, ContainerPolicy policy) {
        var craft = (CraftBlock) block;
        var level = craft.getCraftWorld().getHandle();
        var pos = craft.getPosition();
        TickThread.ensureTickThread(level, pos, "Container release requires its owning region");
        var current = level.getBlockEntity(pos);
        if (!(current instanceof ControlledContainer owned) || owned.policy() != policy) return;
        closeViewers((BaseContainerBlockEntity) current);
        var original = (BaseContainerBlockEntity) current.getType().create(pos, current.getBlockState());
        copy((BaseContainerBlockEntity) current, original, level.registryAccess());
        level.setBlockEntity(original);
        original.setChanged();
    }

    private static void closeViewers(BaseContainerBlockEntity container) {
        var viewers = container.getViewers();
        if (!viewers.isEmpty()) java.util.List.copyOf(viewers).forEach(org.bukkit.entity.HumanEntity::closeInventory);
    }

    private static BaseContainerBlockEntity restorePhysical(BaseContainerBlockEntity original, ContainerPolicy policy,
                                                           HolderLookup.Provider registry) {
        var replacement = controlled(original, policy);
        copy(original, replacement, registry);
        return replacement;
    }

    static BaseContainerBlockEntity controlled(BaseContainerBlockEntity original, ContainerPolicy policy) {
        var pos = original.getBlockPos();
        var state = original.getBlockState();
        var type = original.getClass();
        if (type == ChestBlockEntity.class || type == TrappedChestBlockEntity.class || original instanceof ControlledChest) {
            return new ControlledChest(original.getType(), pos, state, policy);
        }
        if (type == BarrelBlockEntity.class || original instanceof Barrel) return new Barrel(pos, state, policy);
        if (type == ShulkerBoxBlockEntity.class || original instanceof Shulker) return new Shulker(pos, state, policy);
        throw new IllegalArgumentException("Unsupported container " + type.getName());
    }

    static void copy(BaseContainerBlockEntity from, BaseContainerBlockEntity to, HolderLookup.Provider registry) {
        if (from.getType() != to.getType() || !from.getViewers().isEmpty()) {
            throw new IllegalStateException("Cannot replace open or incompatible storage");
        }
        var saved = from.saveWithoutMetadata(registry);
        to.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, registry, saved));
        int max = from instanceof ControlledContainer control ? control.stockLimit() : from.getMaxStackSize();
        to.setMaxStackSize(max);
        var before = from.getContents();
        var after = to.getContents();
        if (before.size() != after.size()) throw new IllegalStateException("Storage size changed");
        for (int i = 0; i < before.size(); i++) {
            if (!ItemStack.matches(before.get(i), after.get(i))) throw new IllegalStateException("Storage changed at " + i);
        }
    }

    /** 返回原版槽位的实时视图，只能在当前区域回调内使用，不得跨 tick 保留。 */
    public static Inventory stock(Inventory physical, ContainerPolicy policy) {
        return new CraftInventory(nativeStock(((CraftInventory) physical).getInventory(), policy));
    }

    static Container nativeStock(Container source, ContainerPolicy policy) {
        if (source instanceof CompoundContainer pair) {
            return new CompoundContainer(nativeStock(pair.container1, policy), nativeStock(pair.container2, policy));
        }
        if (!(source instanceof ControlledContainer owned) || owned.policy() != policy) {
            throw new IllegalStateException("Unbound or mixed container");
        }
        return owned.stock();
    }

    static class Barrel extends BarrelBlockEntity implements ControlledContainer {
        private ContainerPolicy policy;
        private final Container stock = new ContainerStock(this);

        @Override public Container stock() { return stock; }

        Barrel(BlockPos pos, BlockState state, ContainerPolicy policy) {
            super(pos, state);
            this.policy = policy;
        }

        @Override public ContainerPolicy policy() { return policy; }
        @Override public void bind(ContainerPolicy next) { policy = next; }
    }

    static class Shulker extends ShulkerBoxBlockEntity implements ControlledContainer {
        private ContainerPolicy policy;
        private final Container stock = new ContainerStock(this);

        @Override public Container stock() { return stock; }

        Shulker(BlockPos pos, BlockState state, ContainerPolicy policy) {
            super(pos, state);
            this.policy = policy;
        }

        @Override public ContainerPolicy policy() { return policy; }
        @Override public void bind(ContainerPolicy next) { policy = next; }
        @Override public boolean acceptsStock(ItemStack item) {
            return super.canPlaceItemThroughFace(0, item, Direction.UP);
        }
        @Override public boolean canPlaceItemThroughFace(int slot, ItemStack item, Direction side) {
            return policy.flow().accepts && super.canPlaceItemThroughFace(slot, item, side);
        }
        @Override public boolean canTakeItemThroughFace(int slot, ItemStack item, Direction side) {
            return policy.flow().supplies && super.canTakeItemThroughFace(slot, item, side);
        }
    }
}
