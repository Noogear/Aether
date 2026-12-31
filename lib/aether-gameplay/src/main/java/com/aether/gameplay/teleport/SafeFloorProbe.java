package com.aether.gameplay.teleport;

import com.aether.engine.spatial.ChunkColumnProbe;
import com.aether.engine.spatial.SpatialProbe;
import com.destroystokyo.paper.MaterialTags;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Floor safety material lookup tables and non-allocating passability probes. */
final class SafeFloorProbe implements ChunkColumnProbe.FloorClassifier {
    static final Set<Material> DANGER = Collections.unmodifiableSet(EnumSet.of(
            Material.TNT, Material.SCULK_SHRIEKER, Material.LAVA, Material.WATER, Material.FIRE, Material.SOUL_FIRE,
            Material.CAMPFIRE, Material.SOUL_CAMPFIRE, Material.CACTUS, Material.MAGMA_BLOCK,
            Material.SWEET_BERRY_BUSH, Material.POWDER_SNOW, Material.WITHER_ROSE, Material.POINTED_DRIPSTONE,
            Material.NETHER_PORTAL, Material.END_PORTAL, Material.END_GATEWAY, Material.BUBBLE_COLUMN
    ));
    private final EnumSet<Material> unsafe;

    // 在服务器资源就绪时展开标签。区块线程只查询当前快照，不访问标签注册表。
    static SafeFloorProbe fromTags() {
        return new SafeFloorProbe(List.of(
                Tag.CHAINS.getValues(), Tag.BARS.getValues(), Tag.FENCES.getValues(), Tag.FENCE_GATES.getValues(),
                Tag.WALLS.getValues(), Tag.ALL_SIGNS.getValues(), Tag.BANNERS.getValues(), Tag.DOORS.getValues(),
                Tag.RAILS.getValues(), Tag.PRESSURE_PLATES.getValues(), Tag.BUTTONS.getValues(), Tag.CANDLES.getValues(),
                Tag.WOOL_CARPETS.getValues(), MaterialTags.GLASS_PANES.getValues(), MaterialTags.TORCHES.getValues()));
    }

    SafeFloorProbe(List<Set<Material>> groups) {
        unsafe = EnumSet.of(Material.END_ROD, Material.BAMBOO, Material.COBWEB, Material.LADDER,
                Material.SCAFFOLDING, Material.MOSS_CARPET, Material.PALE_MOSS_CARPET);
        unsafe.addAll(DANGER);
        for (var group : groups) unsafe.addAll(group);
    }

    @Override public double standableTopY(Material type, int blockY, double localMaxY) {
        return unsafe.contains(type) ? Double.NaN : blockY + localMaxY;
    }

    @Override public boolean isClear(Material type, boolean emptyCollision) {
        return emptyCollision && !DANGER.contains(type);
    }

    static boolean clear(World world, int x, int y, int z) {
        if (SpatialProbe.probePassability(world, x, y, z) != SpatialProbe.BlockPassability.PASSABLE) return false;
        Material type = SpatialProbe.blockTypeIfLoaded(world, x, y, z);
        return type != null && !DANGER.contains(type);
    }
}
