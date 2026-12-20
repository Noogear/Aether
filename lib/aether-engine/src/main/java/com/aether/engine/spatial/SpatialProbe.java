package com.aether.engine.spatial;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.collisions.block.CollisionBlockState;
import ca.spottedleaf.moonrise.patches.getblock.GetBlockChunk;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.core.contract.ZeroAlloc;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.function.Consumer;

/**
 * Zero-chunk-load, zero-wrapper Moonrise world block collision & AABB entity queries.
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

    private static final class EntityScratch {
        boolean inUse;
        final ArrayList<Entity> buffer = new ArrayList<>(32);
    }

    private static final ThreadLocal<EntityScratch> SCRATCH = ThreadLocal.withInitial(EntityScratch::new);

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
            World world,
            int minChunkX,
            int minChunkZ,
            int maxChunkX,
            int maxChunkZ
    ) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        return ((ChunkSystemLevel) level).moonrise$areChunksLoaded(minChunkX, minChunkZ, maxChunkX, maxChunkZ);
    }

    /**
     * Reentrant-safe zero-list-allocation entity AABB scan backed directly by Moonrise {@code EntityLookup}
     * with early-stop limit (replaces {@code World#getNearbyEntities}).
     */
    public static int forEachEntityInBox(
            World world,
            double minX,
            double minY,
            double minZ,
            double maxX,
            double maxY,
            double maxZ,
            int maxResults,
            Consumer<org.bukkit.entity.Entity> consumer
    ) {
        if (maxResults <= 0) {
            return 0;
        }
        ServerLevel level = ((CraftWorld) world).getHandle();
        AABB box = new AABB(minX, minY, minZ, maxX, maxY, maxZ);
        EntityScratch holder = SCRATCH.get();
        if (!holder.inUse) {
            holder.inUse = true;
            try {
                return collectAndDispatch(level, box, maxResults, holder.buffer, consumer);
            } finally {
                boolean oversized = holder.buffer.size() > 128;
                holder.buffer.clear();
                if (oversized) {
                    holder.buffer.trimToSize();
                }
                holder.inUse = false;
            }
        }
        ArrayList<Entity> fallback = new ArrayList<>(Math.min(maxResults, 32));
        return collectAndDispatch(level, box, maxResults, fallback, consumer);
    }

    private static int collectAndDispatch(
            ServerLevel level,
            AABB box,
            int maxResults,
            ArrayList<Entity> buffer,
            Consumer<org.bukkit.entity.Entity> consumer
    ) {
        ((ChunkSystemLevel) level).moonrise$getEntityLookup().getEntities((Entity) null, box, buffer, null, maxResults);
        int count = buffer.size();
        for (int i = 0; i < count; i++) {
            consumer.accept(buffer.get(i).getBukkitEntity());
        }
        return count;
    }

    private static @Nullable BlockState blockStateIfLoaded(ServerLevel level, int x, int y, int z) {
        LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(x >> 4, z >> 4);
        return chunk != null ? ((GetBlockChunk) chunk).moonrise$getBlock(x, y, z) : null;
    }
}
