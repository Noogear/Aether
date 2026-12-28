package com.aether.engine.ui.menu;

import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;

/**
 * Package-private pure Vanilla container geometry and click-action mapper for {@link NativeContainerMenu}.
 */
final class NativeMenuGeometry {

    private NativeMenuGeometry() {}

    static MenuClick.Action mapAction(int button, ContainerInput input) {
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

    static MenuType<?> menuTypeFor(MenuKind kind) {
        return switch (kind) {
            case CHEST_1 -> MenuType.GENERIC_9x1;
            case CHEST_2 -> MenuType.GENERIC_9x2;
            case CHEST_3 -> MenuType.GENERIC_9x3;
            case CHEST_4 -> MenuType.GENERIC_9x4;
            case CHEST_5 -> MenuType.GENERIC_9x5;
            case CHEST_6 -> MenuType.GENERIC_9x6;
            case GRID_3X3 -> MenuType.GENERIC_3x3;
            case HOPPER -> MenuType.HOPPER;
            case CARTOGRAPHY_TABLE -> MenuType.CARTOGRAPHY_TABLE;
        };
    }

    static int topSlotX(MenuKind kind, int index) {
        return switch (kind) {
            case HOPPER -> 44 + index * 18;
            case CARTOGRAPHY_TABLE -> index == 2 ? 145 : 15;
            case GRID_3X3 -> 62 + (index % 3) * 18;
            default -> 8 + (index % 9) * 18;
        };
    }

    static int topSlotY(MenuKind kind, int index) {
        return switch (kind) {
            case HOPPER -> 20;
            case CARTOGRAPHY_TABLE -> index == 0 ? 15 : index == 1 ? 52 : 39;
            case GRID_3X3 -> 17 + (index / 3) * 18;
            default -> 18 + (index / 9) * 18;
        };
    }

    static int playerInventoryY(MenuKind kind) {
        return switch (kind) {
            case HOPPER -> 51;
            case GRID_3X3, CARTOGRAPHY_TABLE -> 84;
            default -> 103 + (kind.rows() - 4) * 18;
        };
    }
}
