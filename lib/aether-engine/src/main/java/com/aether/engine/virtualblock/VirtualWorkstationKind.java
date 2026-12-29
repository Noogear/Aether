package com.aether.engine.virtualblock;

import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

/**
 * Full-cube vanilla workstation blocks supported natively by {@link VirtualBlockService} without
 * real server-side world mutations or extra thread hops.
 */
public enum VirtualWorkstationKind {
    CRAFTING_TABLE,
    LOOM,
    SMITHING_TABLE,
    CARTOGRAPHY_TABLE;

    /** Maps a vanilla block {@link Material} to its {@link VirtualWorkstationKind}, or {@code null}. */
    public static @Nullable VirtualWorkstationKind fromMaterial(@Nullable Material material) {
        if (material == null) return null;
        return switch (material) {
            case CRAFTING_TABLE -> CRAFTING_TABLE;
            case LOOM -> LOOM;
            case SMITHING_TABLE -> SMITHING_TABLE;
            case CARTOGRAPHY_TABLE -> CARTOGRAPHY_TABLE;
            default -> null;
        };
    }
}
