package com.aether.engine.spatial;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.collisions.block.CollisionBlockState;
import ca.spottedleaf.moonrise.patches.getblock.GetBlockChunk;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.core.contract.ZeroAlloc;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.jspecify.annotations.Nullable;

/**
 * Zero-chunk-load, zero-wrapper Moonrise world block collision &amp; AABB entity queries.
 * Exposes pure Paper/primitive signatures while executing directly against Moonrise internals.
 */
@HotPath
@RegionThreadOnly
public final class SpatialProbe {

    public enum BlockPassability {
        PASSABLE,
        SOLID,
        UNLOADED
    }

    private SpatialProbe() {}

    /** O(1) cached Moonrise collision check without allocating {@code BlockPos} or loading unloaded chunks. */
    @ZeroAlloc
    public static BlockPassability probePassability(World world, int x, int y, int z) {
        BlockState state = blockStateIfLoaded(((CraftWorld) world).getHandle(), x, y, z);
        if (state == null) {
            return BlockPassability.UNLOADED;
        }
        return ((CollisionBlockState) state).moonrise$emptyCollisionShape()
                ? BlockPassability.PASSABLE
                : BlockPassability.SOLID;
    }

    @ZeroAlloc
    public static boolean isFullCubeOccluding(World world, int x, int y, int z) {
        BlockState state = blockStateIfLoaded(((CraftWorld) world).getHandle(), x, y, z);
        return state != null && ((CollisionBlockState) state).moonrise$occludesFullBlock();
    }

    @ZeroAlloc
    public static boolean areChunksLoaded(
            World world, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ
    ) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        int x0 = Math.min(minChunkX, maxChunkX), x1 = Math.max(minChunkX, maxChunkX);
        int z0 = Math.min(minChunkZ, maxChunkZ), z1 = Math.max(minChunkZ, maxChunkZ);
        for (int cx = x0; cx <= x1; cx++) {
            for (int cz = z0; cz <= z1; cz++) {
                TickThread.ensureTickThread(level, cx, cz, "SpatialProbe must run on owning region thread");
            }
        }
        return ((ChunkSystemLevel) level).moonrise$areChunksLoaded(x0, z0, x1, z1);
    }

    private static @Nullable BlockState blockStateIfLoaded(ServerLevel level, int x, int y, int z) {
        int cx = x >> 4, cz = z >> 4;
        TickThread.ensureTickThread(level, cx, cz, "SpatialProbe must run on owning region thread");
        LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
        return chunk != null ? ((GetBlockChunk) chunk).moonrise$getBlock(x, y, z) : null;
    }
}
