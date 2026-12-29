package com.aether.engine.virtualblock;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.item.Materials;
import com.aether.engine.ui.menu.MenuKind;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;

/**
 * Shared Paper 26.3 virtual-block geometry probes and vanilla container/workstation protocol
 * classifiers backed by cached NMS collision-shape queries on live servers.
 */
@ThreadSafe
public final class VirtualBlockTypes {

    private static final byte UNKNOWN = 0;
    private static final byte TRUE = 1;
    private static final byte FALSE = -1;

    private static final boolean HAS_NATIVE_SERVER =
            VirtualBlockTypes.class.getClassLoader().getResource("org/bukkit/craftbukkit/block/CraftBlockType.class") != null;
    private static final int MATERIAL_COUNT = Material.values().length;
    private static final byte[] FULL_CUBE_CACHE = new byte[MATERIAL_COUNT];
    private static final byte[] MINEABLE_FULL_CUBE_CACHE = new byte[MATERIAL_COUNT];
    private static final @Nullable MenuKind[] CONTAINER_KINDS = buildContainerKinds();

    private VirtualBlockTypes() {}

    /**
     * Returns {@code true} when {@code material}'s default block state has an exact full 1x1x1
     * collision shape and is neither air nor bedrock (preventing rubber-banding on bedrock anchors).
     */
    public static boolean isFullCubeSolid(@Nullable Material material) {
        if (Materials.isAir(material) || material == Material.BEDROCK || material.isLegacy()) {
            return false;
        }
        if (!ensureNmsReady()) {
            return true;
        }
        int ord = material.ordinal();
        byte cached = FULL_CUBE_CACHE[ord];
        if (cached != UNKNOWN) return cached == TRUE;
        boolean result = VirtualBlockGeometry.isFullCubeSolid(material);
        FULL_CUBE_CACHE[ord] = result ? TRUE : FALSE;
        return result;
    }

    /**
     * Returns {@code true} when {@code material} is a full 1x1x1 solid cube and survival-mineable
     * ({@code destroySpeed >= 0}, rejecting bedrock, barriers, command blocks, and structure blocks).
     */
    public static boolean isMineableFullCube(@Nullable Material material) {
        if (Materials.isAir(material) || material == Material.BEDROCK || material == Material.BARRIER
                || material.isLegacy()) {
            return false;
        }
        if (!ensureNmsReady()) {
            return true;
        }
        int ord = material.ordinal();
        byte cached = MINEABLE_FULL_CUBE_CACHE[ord];
        if (cached != UNKNOWN) return cached == TRUE;
        boolean result = VirtualBlockGeometry.isMineableFullCube(material);
        MINEABLE_FULL_CUBE_CACHE[ord] = result ? TRUE : FALSE;
        return result;
    }

    /** Returns {@code true} when {@code blockData}'s underlying block state has a full 1x1x1 collision shape. */
    public static boolean isFullCubeSolid(@Nullable BlockData blockData) {
        if (blockData == null) return false;
        if (ensureNmsReady()) {
            return VirtualBlockGeometry.isFullCubeSolid(blockData);
        }
        return isFullCubeSolid(blockData.getMaterial());
    }

    /** Returns the native {@link MenuKind} for any supported full-cube vanilla container block, or {@code null}. */
    public static @Nullable MenuKind containerMenuKind(@Nullable Material material) {
        if (material == null) return null;
        return CONTAINER_KINDS[material.ordinal()];
    }

    /** Returns the native {@link VirtualWorkstationKind} for supported full-cube workstations, or {@code null}. */
    public static @Nullable VirtualWorkstationKind workstationKind(@Nullable Material material) {
        return VirtualWorkstationKind.fromMaterial(material);
    }

    /** Returns the {@link VirtualFurnaceKind} for a vanilla furnace material, or {@code null}. */
    public static @Nullable VirtualFurnaceKind furnaceKind(@Nullable Material material) {
        return VirtualFurnaceKind.fromMaterial(material);
    }

    /** Maps a container {@link MenuKind} to its {@link VirtualFurnaceKind}, or {@code null}. */
    public static @Nullable VirtualFurnaceKind furnaceKind(@Nullable MenuKind kind) {
        return VirtualFurnaceKind.fromMenuKind(kind);
    }

    /** Builds the native client-localized Adventure translation component for a vanilla block. */
    public static Component defaultBlockTitle(Material material) {
        Objects.requireNonNull(material, "material");
        return Component.translatable("block.minecraft." + material.name().toLowerCase(Locale.ROOT));
    }

    private static boolean ensureNmsReady() {
        return HAS_NATIVE_SERVER && VirtualBlockGeometry.isNmsBootstrapped();
    }

    private static @Nullable MenuKind[] buildContainerKinds() {
        Material[] values = Material.values();
        @Nullable MenuKind[] table = new MenuKind[values.length];
        for (Material m : values) {
            if (m.isLegacy()) continue;
            MenuKind kind = classifyContainer(m);
            if (kind != null) {
                table[m.ordinal()] = kind;
            }
        }
        return table;
    }

    private static @Nullable MenuKind classifyContainer(Material m) {
        VirtualFurnaceKind furnace = VirtualFurnaceKind.fromMaterial(m);
        if (furnace != null) return furnace.menuKind();
        if (m == Material.SHULKER_BOX || m.name().endsWith("_SHULKER_BOX")) {
            return MenuKind.SHULKER_BOX;
        }
        return switch (m) {
            case BARREL -> MenuKind.CHEST_3;
            case DISPENSER, DROPPER, CRAFTER -> MenuKind.GRID_3X3;
            default -> null;
        };
    }
}
