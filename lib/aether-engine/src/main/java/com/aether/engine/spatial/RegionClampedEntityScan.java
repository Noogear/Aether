package com.aether.engine.spatial;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.EntityLookup;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Predicate;

/**
 * Package-private region-clamped fallback for {@link NearbyEntityQuery}.
 * On Paper and within a single Folia region, callers take the direct {@link EntityLookup} path.
 * When a query bounding box grazes an adjacent Folia region boundary while executing on a valid
 * tick thread, this helper scans only chunks owned by the current thread instead of throwing.
 */
final class RegionClampedEntityScan {

    private static final double ENTITY_BOX_MARGIN = 2.0D;

    private RegionClampedEntityScan() {}

    /**
     * Returns {@code true} when the full bounding box is owned by the current tick thread (direct path).
     * Throws via {@link TickThread#ensureTickThread} if invoked off tick threads; returns {@code false}
     * when on a Folia tick thread whose query box partially crosses into another region.
     */
    static boolean isFullBoxOwnedOrThrow(ServerLevel level, AABB box) {
        if (TickThread.isTickThreadFor(level, box)) return true;
        if (!TickThread.isTickThread()) {
            TickThread.ensureTickThread(level, box, "Cannot query nearby entities off region thread");
        }
        return false;
    }

    /**
     * Returns {@code true} when {@code (chunkX, chunkZ)} is owned by the current tick thread;
     * throws off tick threads, or returns {@code false} when grazing another Folia region.
     */
    static boolean isChunkOwnedOrThrow(ServerLevel level, int chunkX, int chunkZ) {
        if (TickThread.isTickThreadFor(level, chunkX, chunkZ)) return true;
        if (!TickThread.isTickThread()) {
            TickThread.ensureTickThread(level, chunkX, chunkZ, "Cannot query chunk entities off region thread");
        }
        return false;
    }

    static <T extends Entity> void getByType(
            ServerLevel level, EntityLookup lookup, EntityType<T> type, AABB box,
            List<? super T> into, Predicate<? super T> predicate, int maxCount
    ) {
        forEachOwnedSlice(level, lookup, box, slices -> slices.getEntities(type, box, into, predicate, maxCount));
    }

    static <T extends Entity> void getByClass(
            ServerLevel level, EntityLookup lookup, Class<? extends T> clazz, @Nullable Entity except,
            AABB box, List<? super T> into, Predicate<? super T> predicate, int maxCount
    ) {
        forEachOwnedSlice(level, lookup, box, slices -> slices.getEntities(clazz, except, box, into, predicate, maxCount));
    }

    static void getAll(
            ServerLevel level, EntityLookup lookup, @Nullable Entity except,
            AABB box, List<Entity> into, Predicate<? super Entity> predicate, int maxCount
    ) {
        forEachOwnedSlice(level, lookup, box, slices -> slices.getEntities(except, box, into, predicate, maxCount));
    }

    private static void forEachOwnedSlice(
            ServerLevel level, EntityLookup lookup, AABB box, Predicate<ChunkEntitySlices> sliceConsumer
    ) {
        int minCx = ((int) Math.floor(box.minX - ENTITY_BOX_MARGIN)) >> 4;
        int maxCx = ((int) Math.floor(box.maxX + ENTITY_BOX_MARGIN)) >> 4;
        int minCz = ((int) Math.floor(box.minZ - ENTITY_BOX_MARGIN)) >> 4;
        int maxCz = ((int) Math.floor(box.maxZ + ENTITY_BOX_MARGIN)) >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (!TickThread.isTickThreadFor(level, cx, cz)) continue;
                ChunkEntitySlices slices = lookup.getChunk(cx, cz);
                if (slices != null && sliceConsumer.test(slices)) return;
            }
        }
    }
}
