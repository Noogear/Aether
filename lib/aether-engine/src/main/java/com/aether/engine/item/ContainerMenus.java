package com.aether.engine.item;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.monster.Shulker;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.ShulkerBoxMenu;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.phys.Vec3;

/** 原版窗口只消费已绑定的真实槽位。物理锁、距离和潜影盒开盖空间仍由方块决定。 */
@com.aether.core.contract.ThreadContracts.RegionThreadOnly
final class ContainerMenus {
    private ContainerMenus() {}

    static boolean open(ServerPlayer viewer, Container source, Container stock) {
        if (!canOpen(source, viewer)) return false;
        int size = stock.getContainerSize();
        if (source instanceof ShulkerBoxBlockEntity box) {
            if (size != 27) throw new IllegalArgumentException("Vanilla shulker menu requires 27 slots");
            if (!hasClearance(box)) return false;
            return viewer.openMenu(new SimpleMenuProvider((id, inv, user) -> new ShulkerBoxMenu(id, inv, stock),
                    box.getDisplayName())).isPresent();
        }
        var type = menuType(size);
        return viewer.openMenu(new SimpleMenuProvider((id, inv, user) -> new ChestMenu(type, id, inv, stock, size / 9),
                title(source))).isPresent();
    }

    static MenuType<ChestMenu> menuType(int size) {
        return switch (size) {
            case 9 -> MenuType.GENERIC_9x1;
            case 18 -> MenuType.GENERIC_9x2;
            case 27 -> MenuType.GENERIC_9x3;
            case 36 -> MenuType.GENERIC_9x4;
            case 45 -> MenuType.GENERIC_9x5;
            case 54 -> MenuType.GENERIC_9x6;
            default -> throw new IllegalArgumentException("Custom interaction required for " + size + " slots");
        };
    }

    private static boolean canOpen(Container source, ServerPlayer viewer) {
        if (source instanceof CompoundContainer pair) {
            return canOpen(pair.container1, viewer) && canOpen(pair.container2, viewer);
        }
        return source instanceof BaseContainerBlockEntity entity && entity.stillValid(viewer) && entity.canOpen(viewer);
    }

    private static Component title(Container source) {
        if (source instanceof BaseContainerBlockEntity entity) return entity.getDisplayName();
        var pair = (CompoundContainer) source;
        var first = (BaseContainerBlockEntity) pair.container1;
        var second = (BaseContainerBlockEntity) pair.container2;
        if (first.hasCustomName()) return first.getDisplayName();
        if (second.hasCustomName()) return second.getDisplayName();
        return Component.translatable("container.chestDouble");
    }

    private static boolean hasClearance(ShulkerBoxBlockEntity box) {
        if (box.getAnimationStatus() != ShulkerBoxBlockEntity.AnimationStatus.CLOSED) return true;
        var facing = box.getBlockState().getValue(ShulkerBoxBlock.FACING);
        var extension = Shulker.getProgressDeltaAabb(1, facing, 0, 0.5F, Vec3.atBottomCenterOf(box.getBlockPos()));
        return box.getLevel().noCollision(extension.deflate(1.0E-6));
    }
}
