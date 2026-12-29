package com.aether.engine.virtualblock;

import com.aether.engine.ui.menu.MenuKind;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

/**
 * Vanilla smelting furnace families supported natively by {@link VirtualFurnace} with Paper 26.3
 * recipe and fuel resolution.
 */
public enum VirtualFurnaceKind {
    FURNACE(200, MenuKind.FURNACE),
    BLAST_FURNACE(100, MenuKind.BLAST_FURNACE),
    SMOKER(100, MenuKind.SMOKER);

    private final int defaultCookTicks;
    private final MenuKind menuKind;

    VirtualFurnaceKind(int defaultCookTicks, MenuKind menuKind) {
        this.defaultCookTicks = defaultCookTicks;
        this.menuKind = menuKind;
    }

    /** Vanilla baseline cooking duration in ticks for this furnace type. */
    public int defaultCookTicks() {
        return defaultCookTicks;
    }

    /** Native container {@link MenuKind} corresponding to this furnace family. */
    public MenuKind menuKind() {
        return menuKind;
    }

    /** Maps a container {@link MenuKind} to its smelting {@link VirtualFurnaceKind}, or {@code null}. */
    public static @Nullable VirtualFurnaceKind fromMenuKind(@Nullable MenuKind kind) {
        if (kind == null) return null;
        return switch (kind) {
            case FURNACE -> FURNACE;
            case BLAST_FURNACE -> BLAST_FURNACE;
            case SMOKER -> SMOKER;
            default -> null;
        };
    }

    /** Maps a vanilla block {@link Material} to its smelting {@link VirtualFurnaceKind}, or {@code null}. */
    public static @Nullable VirtualFurnaceKind fromMaterial(@Nullable Material material) {
        if (material == null) return null;
        return switch (material) {
            case FURNACE -> FURNACE;
            case BLAST_FURNACE -> BLAST_FURNACE;
            case SMOKER -> SMOKER;
            default -> null;
        };
    }
}
