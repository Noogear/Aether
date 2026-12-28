package com.aether.gameplay.managedblock;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.spatial.SpatialProbe;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.TileState;

import java.util.List;

/**
 * Package-private validation and replaceability rules for timed temporary block placements.
 */
final class TempBlockRules {

    private TempBlockRules() {}

    static long validateBatchChunkKey(List<Block> blocks) {
        if (blocks.isEmpty()) {
            throw new IllegalArgumentException("Invalid temporary placement");
        }
        var first = blocks.getFirst();
        var world = first.getWorld();
        int cx = first.getX() >> 4;
        int cz = first.getZ() >> 4;
        long[] seen = new long[blocks.size()];
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.get(i);
            if (block.getWorld() != world || (block.getX() >> 4) != cx || (block.getZ() >> 4) != cz) {
                throw new IllegalArgumentException("Temporary placement crosses chunk boundary");
            }
            long pos = PackedPos.packBlock(block.getX(), block.getY(), block.getZ());
            for (int j = 0; j < i; j++) {
                if (seen[j] == pos) {
                    throw new IllegalArgumentException("Duplicate temporary placement block");
                }
            }
            seen[i] = pos;
        }
        return PackedPos.packChunk(cx, cz);
    }

    static boolean isUnreplaceable(Block block) {
        Material type = block.getType();
        if (type == Material.AIR || type == Material.CAVE_AIR || type == Material.VOID_AIR) {
            return false;
        }
        if (Bukkit.getServer() != null && type.getHardness() < 0.0F) {
            return true;
        }
        switch (type) {
            case BEDROCK, BARRIER, END_PORTAL_FRAME, END_PORTAL, NETHER_PORTAL, END_GATEWAY -> {
                return true;
            }
            default -> {}
        }
        return Bukkit.getServer() != null
                ? SpatialProbe.hasBlockEntityIfLoaded(block.getWorld(), block.getX(), block.getY(), block.getZ())
                : block.getState() instanceof TileState;
    }
}
