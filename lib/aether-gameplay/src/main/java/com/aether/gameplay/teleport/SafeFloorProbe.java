package com.aether.gameplay.teleport;

import com.aether.engine.spatial.ChunkColumnProbe;
import com.aether.engine.spatial.SpatialProbe;
import org.bukkit.Material;
import org.bukkit.World;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Floor safety material lookup tables and non-allocating passability probes. */
final class SafeFloorProbe {
    private static final List<String> UNSAFE_FLOOR_SUFFIXES = List.of(
            "_FENCE", "_FENCE_GATE", "_WALL", "_PANE", "_CARPET", "_RAIL",
            "_PRESSURE_PLATE", "_BUTTON", "_TORCH", "_BANNER", "_SIGN",
            "_HANGING_SIGN", "_DOOR", "_CANDLE"
    );
    private static final Set<String> UNSAFE_FLOOR_EXACT = Set.of(
            "IRON_BARS", "CHAIN", "END_ROD", "BAMBOO", "COBWEB", "LADDER", "SCAFFOLDING"
    );
    static final Set<Material> DANGER = Collections.unmodifiableSet(EnumSet.of(
            Material.LAVA, Material.WATER, Material.FIRE, Material.SOUL_FIRE,
            Material.CAMPFIRE, Material.SOUL_CAMPFIRE, Material.CACTUS, Material.MAGMA_BLOCK,
            Material.SWEET_BERRY_BUSH, Material.POWDER_SNOW, Material.WITHER_ROSE, Material.POINTED_DRIPSTONE,
            Material.NETHER_PORTAL, Material.END_PORTAL, Material.END_GATEWAY, Material.BUBBLE_COLUMN
    ));
    static final Set<Material> UNSAFE_FLOOR = buildUnsafeFloorSet();
    static final ChunkColumnProbe.FloorClassifier CLASSIFIER = new ChunkColumnProbe.FloorClassifier() {
        @Override
        public double standableTopY(Material type, int blockY, double localMaxY) {
            return (DANGER.contains(type) || UNSAFE_FLOOR.contains(type)) ? Double.NaN : blockY + localMaxY;
        }

        @Override
        public boolean isClear(Material type, boolean emptyCollision) {
            return emptyCollision && !DANGER.contains(type);
        }
    };

    private SafeFloorProbe() {}

    private static Set<Material> buildUnsafeFloorSet() {
        EnumSet<Material> set = EnumSet.noneOf(Material.class);
        for (Material m : Material.values()) {
            if (isUnsafeFloorName(m.name())) set.add(m);
        }
        return Collections.unmodifiableSet(set);
    }

    static boolean isUnsafeFloorName(String name) {
        if (UNSAFE_FLOOR_EXACT.contains(name)) return true;
        for (String suffix : UNSAFE_FLOOR_SUFFIXES) {
            if (name.endsWith(suffix)) return true;
        }
        return false;
    }

    static double standableFloorTopY(World world, int x, int y, int z) {
        Material type = SpatialProbe.blockTypeIfLoaded(world, x, y, z);
        if (type == null || DANGER.contains(type) || UNSAFE_FLOOR.contains(type)) return Double.NaN;
        return SpatialProbe.blockMaxYIfLoaded(world, x, y, z);
    }

    static boolean clear(World world, int x, int y, int z) {
        if (SpatialProbe.probePassability(world, x, y, z) != SpatialProbe.BlockPassability.PASSABLE) return false;
        Material type = SpatialProbe.blockTypeIfLoaded(world, x, y, z);
        return type != null && !DANGER.contains(type);
    }
}
