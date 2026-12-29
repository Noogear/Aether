package com.aether.engine.ui.menu;

import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;

/**
 * Package-private pure Vanilla container geometry and click-action mapper for {@link NativeContainerMenu}.
 */
final class NativeMenuGeometry {

    private static final int[] FURNACE_X = {56, 56, 116};
    private static final int[] FURNACE_Y = {17, 53, 35};
    private static final int[] BREWING_X = {56, 79, 102, 79, 17};
    private static final int[] BREWING_Y = {51, 58, 51, 17, 17};
    private static final int[] CARTOGRAPHY_X = {15, 15, 145};
    private static final int[] CARTOGRAPHY_Y = {15, 52, 39};

    private static final MenuType<?>[] MENU_TYPES = buildMenuTypes();

    private NativeMenuGeometry() {}

    private static MenuType<?>[] buildMenuTypes() {
        MenuType<?>[] table = new MenuType<?>[MenuKind.values().length];
        table[MenuKind.CHEST_1.ordinal()] = MenuType.GENERIC_9x1;
        table[MenuKind.CHEST_2.ordinal()] = MenuType.GENERIC_9x2;
        table[MenuKind.CHEST_3.ordinal()] = MenuType.GENERIC_9x3;
        table[MenuKind.CHEST_4.ordinal()] = MenuType.GENERIC_9x4;
        table[MenuKind.CHEST_5.ordinal()] = MenuType.GENERIC_9x5;
        table[MenuKind.CHEST_6.ordinal()] = MenuType.GENERIC_9x6;
        table[MenuKind.SHULKER_BOX.ordinal()] = MenuType.SHULKER_BOX;
        table[MenuKind.GRID_3X3.ordinal()] = MenuType.GENERIC_3x3;
        table[MenuKind.HOPPER.ordinal()] = MenuType.HOPPER;
        table[MenuKind.FURNACE.ordinal()] = MenuType.FURNACE;
        table[MenuKind.BLAST_FURNACE.ordinal()] = MenuType.BLAST_FURNACE;
        table[MenuKind.SMOKER.ordinal()] = MenuType.SMOKER;
        table[MenuKind.BREWING_STAND.ordinal()] = MenuType.BREWING_STAND;
        table[MenuKind.CARTOGRAPHY_TABLE.ordinal()] = MenuType.CARTOGRAPHY_TABLE;
        return table;
    }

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
        return MENU_TYPES[kind.ordinal()];
    }

    static int topSlotX(MenuKind kind, int index) {
        return switch (kind) {
            case HOPPER -> 44 + index * 18;
            case GRID_3X3 -> 62 + (index % 3) * 18;
            case FURNACE, BLAST_FURNACE, SMOKER -> FURNACE_X[index];
            case BREWING_STAND -> BREWING_X[index];
            case CARTOGRAPHY_TABLE -> CARTOGRAPHY_X[index];
            default -> 8 + (index % 9) * 18;
        };
    }

    static int topSlotY(MenuKind kind, int index) {
        return switch (kind) {
            case HOPPER -> 20;
            case GRID_3X3 -> 17 + (index / 3) * 18;
            case FURNACE, BLAST_FURNACE, SMOKER -> FURNACE_Y[index];
            case BREWING_STAND -> BREWING_Y[index];
            case CARTOGRAPHY_TABLE -> CARTOGRAPHY_Y[index];
            default -> 18 + (index / 9) * 18;
        };
    }

    static int playerInventoryY(MenuKind kind) {
        return switch (kind) {
            case HOPPER -> 51;
            case SHULKER_BOX, GRID_3X3, FURNACE, BLAST_FURNACE, SMOKER, BREWING_STAND, CARTOGRAPHY_TABLE -> 84;
            default -> 103 + (kind.rows() - 4) * 18;
        };
    }
}
