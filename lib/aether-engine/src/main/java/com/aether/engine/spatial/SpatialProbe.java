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
import org.bukkit.util.BoundingBox;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;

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
        TickThread.ensureTickThread(level, minChunkX, minChunkZ, "SpatialProbe must run on owning region thread");
        return ((ChunkSystemLevel) level).moonrise$areChunksLoaded(minChunkX, minChunkZ, maxChunkX, maxChunkZ);
    }

    /** Delegates to {@link NearbyEntityQuery#forEachInBox} (filters removed entities and reuses single scratch pool). */
    public static int forEachEntityInBox(
            World world, double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ, int maxResults,
            Consumer<org.bukkit.entity.Entity> consumer
    ) {
        if (maxResults <= 0) return 0;
        return NearbyEntityQuery.forEachInBox(
                world, new BoundingBox(minX, minY, minZ, maxX, maxY, maxZ), maxResults, null, consumer
        );
    }

    private static @Nullable BlockState blockStateIfLoaded(ServerLevel level, int x, int y, int z) {
        int cx = x >> 4, cz = z >> 4;
        TickThread.ensureTickThread(level, cx, cz, "SpatialProbe must run on owning region thread");
        LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
        return chunk != null ? ((GetBlockChunk) chunk).moonrise$getBlock(x, y, z) : null;
    }
}
