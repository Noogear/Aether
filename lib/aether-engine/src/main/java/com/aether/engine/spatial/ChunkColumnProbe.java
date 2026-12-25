package com.aether.engine.spatial;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.collisions.block.CollisionBlockState;
import ca.spottedleaf.moonrise.patches.collisions.shape.CollisionVoxelShape;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.block.CraftBlockType;
import org.jspecify.annotations.Nullable;

/**
 * Chunk-scoped Moonrise safe-spot scanner resolving {@link LevelChunk}, {@link Heightmap}, and
 * {@link LevelChunkSection} arrays once per chunk with zero per-Y {@code TickThread} or chunk-map
 * lookups and zero {@code BlockPos} allocations for constant-shape blocks.
 */
@HotPath
@RegionThreadOnly
public final class ChunkColumnProbe {

    /** Material and collision classifier supplied by higher-level teleport policies. */
    public interface FloorClassifier {
        /** Returns world-independent top Y offset or full {@code y + localMax} when standable, else {@code Double.NaN}. */
        double standableTopY(Material type, int blockY, double localMaxY);

        /** Returns {@code true} if the block can safely occupy head or body space. */
        boolean isClear(Material type, boolean emptyCollision);
    }

    /** Coordinate filter evaluated before allocating a {@link Location}. */
    @FunctionalInterface
    public interface LocationPredicate {
        boolean test(int blockX, double floorY, int blockZ);
    }

    private record ChunkContext(
            ServerLevel level, LevelChunk chunk, LevelChunkSection[] sections, Heightmap surface,
            int minY, int maxY, int anchorX, int anchorY, int anchorZ,
            FloorClassifier classifier, LocationPredicate allowed, BlockPos.MutableBlockPos cursor
    ) {}

    /** Shared empty bitmap returned for missing or air-only 16x16x16 chunk sections. */
    public static final long[] EMPTY_SECTION_BITMAP = new long[0];

    private ChunkColumnProbe() {}

    /**
     * Captures a compact 64-long (512-byte) full-cube occlusion bitmap for the requested section
     * when running on the owning region tick thread, returning {@code null} off-thread or unloaded.
     */
    public static long @Nullable [] captureSectionOcclusionBitmap(World world, int chunkX, int chunkZ, int sectionY) {
        if (!(world instanceof CraftWorld craft)) {
            return null;
        }
        ServerLevel level = craft.getHandle();
        if (!TickThread.isTickThreadFor(level, chunkX, chunkZ)) {
            return null;
        }
        LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(chunkX, chunkZ);
        if (chunk == null) {
            return null;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int idx = chunk.getSectionIndexFromSectionY(sectionY);
        if (idx < 0 || idx >= sections.length) {
            return EMPTY_SECTION_BITMAP;
        }
        LevelChunkSection section = sections[idx];
        if (section == null || section.hasOnlyAir()) {
            return EMPTY_SECTION_BITMAP;
        }
        return buildSectionBitmap(section);
    }

    private static long[] buildSectionBitmap(LevelChunkSection section) {
        long[] bits = new long[64];
        boolean anyOpaque = false;
        for (int ly = 0; ly < 16; ly++) {
            int yShift = ly << 8;
            for (int lz = 0; lz < 16; lz++) {
                int yzShift = yShift | (lz << 4);
                for (int lx = 0; lx < 16; lx++) {
                    BlockState state = section.getBlockState(lx, ly, lz);
                    if (((CollisionBlockState) state).moonrise$occludesFullBlock()) {
                        int bitIdx = yzShift | lx;
                        bits[bitIdx >>> 6] |= 1L << (bitIdx & 63);
                        anyOpaque = true;
                    }
                }
            }
        }
        return anyOpaque ? bits : EMPTY_SECTION_BITMAP;
    }

    /**
     * Finds the closest standable coordinate inside loaded chunk {@code (cx, cz)} within
     * {@code maxDistSq} horizontal blocks of {@code anchor}, returning {@code null} if unloaded or empty.
     */
    public static @Nullable Location findBestInChunk(
            World world, int cx, int cz, Location anchor, int maxDistSq,
            FloorClassifier classifier, LocationPredicate allowed
    ) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        TickThread.ensureTickThread(level, cx, cz, "ChunkColumnProbe must run on owning region tick thread");
        LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
        if (chunk == null) return null;
        LevelChunkSection[] sections = chunk.getSections();
        if (isAllAir(sections)) return null;
        Heightmap surface = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);
        int minY = level.getMinY();
        int maxY = minY + level.getHeight() - 1;
        ChunkContext ctx = new ChunkContext(
                level, chunk, sections, surface, minY, maxY,
                anchor.getBlockX(), anchor.getBlockY(), anchor.getBlockZ(),
                classifier, allowed, new BlockPos.MutableBlockPos()
        );
        return scanChunk(world, cx, cz, anchor, maxDistSq, ctx);
    }

    private static @Nullable Location scanChunk(
            World world, int cx, int cz, Location anchor, int maxDistSq, ChunkContext ctx
    ) {
        int baseX = cx << 4, baseZ = cz << 4;
        double anchorFloor = probeAnchorIfInside(ctx, baseX, baseZ);
        if (!Double.isNaN(anchorFloor)) {
            return new Location(world, ctx.anchorX + 0.5, anchorFloor, ctx.anchorZ + 0.5, anchor.getYaw(), anchor.getPitch());
        }
        return findBestCandidate(world, baseX, baseZ, anchor, maxDistSq, ctx);
    }

    private static double probeAnchorIfInside(ChunkContext ctx, int baseX, int baseZ) {
        if (ctx.anchorX < baseX || ctx.anchorX >= baseX + 16 || ctx.anchorZ < baseZ || ctx.anchorZ >= baseZ + 16) {
            return Double.NaN;
        }
        return probeColumn(ctx, ctx.anchorX, ctx.anchorZ);
    }

    private static @Nullable Location findBestCandidate(
            World world, int baseX, int baseZ, Location anchor, int maxDistSq, ChunkContext ctx
    ) {
        int best = Integer.MAX_VALUE;
        int bestX = 0, bestZ = 0;
        double bestY = Double.NaN;
        for (int lx = 0; lx < 16; lx++) {
            int wx = baseX + lx;
            int dx = wx - ctx.anchorX;
            int dx2 = dx * dx;
            if (dx2 >= best || dx2 > maxDistSq) continue;
            for (int lz = 0; lz < 16; lz++) {
                int wz = baseZ + lz;
                int dz = wz - ctx.anchorZ;
                int dist = dx2 + dz * dz;
                if (dist == 0 || dist >= best || dist > maxDistSq) continue;
                double fy = probeColumn(ctx, wx, wz);
                if (Double.isNaN(fy)) continue;
                best = dist;
                bestX = wx;
                bestY = fy;
                bestZ = wz;
            }
        }
        return Double.isNaN(bestY) ? null
                : new Location(world, bestX + 0.5, bestY, bestZ + 0.5, anchor.getYaw(), anchor.getPitch());
    }

    private static double probeColumn(ChunkContext ctx, int wx, int wz) {
        int lx = wx & 15, lz = wz & 15;
        int top = Math.min(ctx.maxY - 1, ctx.surface.getFirstAvailable(lx, lz) + 1);
        if (top <= ctx.minY) return Double.NaN;
        int y0 = Math.min(top, Math.clamp(ctx.anchorY, ctx.minY + 1, ctx.maxY - 1));
        for (int i = 0; i <= 64; i++) {
            int y = y0 + ((i & 1) == 0 ? -i / 2 : (i + 1) / 2);
            if (y <= ctx.minY || y > top) continue;
            double floorY = checkStandable(ctx, wx, y, wz, lx, lz);
            if (!Double.isNaN(floorY) && ctx.allowed.test(wx, floorY, wz)) return floorY;
        }
        return Double.NaN;
    }

    private static double checkStandable(ChunkContext ctx, int wx, int y, int wz, int lx, int lz) {
        BlockState floor = blockState(ctx, y - 1, lx, lz);
        if (floor == null) return Double.NaN;
        double localMax = resolveMaxY(ctx, floor, wx, y - 1, wz);
        if (Double.isNaN(localMax)) return Double.NaN;
        double floorY = ctx.classifier.standableTopY(CraftBlockType.minecraftToBukkit(floor.getBlock()), y - 1, localMax);
        if (Double.isNaN(floorY)) return Double.NaN;
        if (!isSpaceClear(ctx, y, lx, lz) || !isSpaceClear(ctx, y + 1, lx, lz)) return Double.NaN;
        return floorY;
    }

    private static boolean isSpaceClear(ChunkContext ctx, int y, int lx, int lz) {
        BlockState state = blockState(ctx, y, lx, lz);
        if (state == null) return true;
        boolean empty = ((CollisionBlockState) state).moonrise$emptyCollisionShape();
        if (!empty) return false;
        return ctx.classifier.isClear(CraftBlockType.minecraftToBukkit(state.getBlock()), true);
    }

    private static @Nullable BlockState blockState(ChunkContext ctx, int y, int lx, int lz) {
        int secIdx = ctx.chunk.getSectionIndex(y);
        if (secIdx < 0 || secIdx >= ctx.sections.length) return null;
        LevelChunkSection section = ctx.sections[secIdx];
        return (section == null || section.hasOnlyAir()) ? null : section.getBlockState(lx, y & 15, lz);
    }

    private static double resolveMaxY(ChunkContext ctx, BlockState state, int wx, int wy, int wz) {
        CollisionBlockState cbs = (CollisionBlockState) state;
        if (cbs.moonrise$emptyCollisionShape()) return Double.NaN;
        if (cbs.moonrise$occludesFullBlock()) return 1.0;
        VoxelShape shape = cbs.moonrise$getConstantContextCollisionShape();
        if (shape == null) shape = state.getCollisionShape(ctx.level, ctx.cursor.set(wx, wy, wz));
        AABB single = ((CollisionVoxelShape) shape).moonrise$getSingleAABBRepresentation();
        double localMax = single != null ? single.maxY : shape.max(Direction.Axis.Y);
        return Double.isFinite(localMax) && localMax > 0.0 ? localMax : Double.NaN;
    }

    private static boolean isAllAir(LevelChunkSection[] sections) {
        for (LevelChunkSection section : sections) {
            if (section != null && !section.hasOnlyAir()) return false;
        }
        return true;
    }
}
