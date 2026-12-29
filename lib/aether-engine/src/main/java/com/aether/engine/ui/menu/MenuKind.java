package com.aether.engine.ui.menu;

/**
 * Supported native Minecraft container geometries backed directly by Paper 26.3 {@code MenuType}s
 * with zero reflection and zero NMS type leakage.
 */
public enum MenuKind {
    CHEST_1(1, 9),
    CHEST_2(2, 9),
    CHEST_3(3, 9),
    CHEST_4(4, 9),
    CHEST_5(5, 9),
    CHEST_6(6, 9),
    SHULKER_BOX(3, 9),
    GRID_3X3(3, 3),
    HOPPER(1, 5),
    FURNACE(1, 3),
    BLAST_FURNACE(1, 3),
    SMOKER(1, 3),
    BREWING_STAND(1, 5),
    CARTOGRAPHY_TABLE(3, 1);

    private final int rows;
    private final int columns;

    MenuKind(int rows, int columns) {
        this.rows = rows;
        this.columns = columns;
    }

    public int rows() { return rows; }
    public int columns() { return columns; }
    public int size() { return rows * columns; }

    public static MenuKind chestRows(int rows) {
        return switch (rows) {
            case 1 -> CHEST_1;
            case 2 -> CHEST_2;
            case 3 -> CHEST_3;
            case 4 -> CHEST_4;
            case 5 -> CHEST_5;
            case 6 -> CHEST_6;
            default -> throw new IllegalArgumentException("Chest menu rows must be 1..6: " + rows);
        };
    }
}
