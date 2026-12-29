package com.aether.engine.virtualblock;

import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.Material;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.block.CraftBlockType;
import org.bukkit.craftbukkit.block.data.CraftBlockData;

/**
 * Classloader-isolated Paper 26.3 NMS collision-shape and breakability probes for
 * {@link VirtualBlockTypes}. Never loaded in headless {@code paper-api}-only JVMs.
 */
final class VirtualBlockGeometry {

    private VirtualBlockGeometry() {}

    static boolean isNmsBootstrapped() {
        return Bootstrap.bootstrapDuration.get() >= 0L;
    }

    static boolean isFullCubeSolid(Material material) {
        if (material.isLegacy()) return false;
        Block block = CraftBlockType.bukkitToMinecraft(material);
        return block != null && isFullCubeSolidState(block.defaultBlockState());
    }

    static boolean isMineableFullCube(Material material) {
        if (material.isLegacy()) return false;
        Block block = CraftBlockType.bukkitToMinecraft(material);
        if (block == null) return false;
        BlockState state = block.defaultBlockState();
        return isFullCubeSolidState(state)
                && state.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) >= 0.0F;
    }

    static boolean isFullCubeSolid(BlockData blockData) {
        if (!(blockData instanceof CraftBlockData craft)) return false;
        return isFullCubeSolidState(craft.getState());
    }

    private static boolean isFullCubeSolidState(BlockState state) {
        return !state.isAir()
                && !state.is(Blocks.BEDROCK)
                && state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
    }
}
