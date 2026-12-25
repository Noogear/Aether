package com.aether.engine.spatial;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.collisions.block.CollisionBlockState;
import ca.spottedleaf.moonrise.patches.collisions.shape.CollisionVoxelShape;
import ca.spottedleaf.moonrise.patches.getblock.GetBlockChunk;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;
import com.aether.engine.runtime.AetherScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.block.CraftBlockType;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/**
 * Non-chunk-loading Moonrise world block collision probe with 3x3x3 voxel bitmask sampling.
 * Synchronous methods execute at full speed on Paper's tick thread and soft-degrade on cross-region
 * boundaries under Folia instead of throwing. Async sampling uses single-hop dispatch with lazy
 * corner backfill only when a 3x3x3 cube spans separate Folia regions.
 */
@HotPath
public final class SpatialProbe {

    private static final Logger LOG = LoggerFactory.getLogger(SpatialProbe.class);

    /** 27-bit mask with every cell in a 3x3x3 neighborhood marked passable. */
    public static final int ALL_PASSABLE_MASK_27 = 0x07FFFFFF;

    /** Classification of a probed world block for collision and passability checks. */
    public enum BlockPassability {
        PASSABLE,
        SOLID,
        UNLOADED
    }

    private SpatialProbe() {}

    /** Samples already loaded chunks on their owning regions and publishes the completed snapshot once. */
    public static void sampleFlight(AetherScheduler scheduler, World world, FlightSpace.Request request,
                                    java.util.function.Consumer<FlightSpace> ready) {
        if (!world.getUID().equals(request.world())) throw new IllegalArgumentException("World changed");
        scheduler.runAtChunk(world, request.x() >> 4, request.z() >> 4,
                () -> collectFlight(scheduler, world, request, ready));
    }

    private static void collectFlight(AetherScheduler scheduler, World world, FlightSpace.Request request,
                                      java.util.function.Consumer<FlightSpace> ready) {
        int reach = request.radius() + (int) Math.ceil(request.width() * 0.5);
        int x0 = request.x() - reach >> 4, x1 = request.x() + reach >> 4;
        int z0 = request.z() - reach >> 4, z1 = request.z() + reach >> 4;
        int count = (x1 - x0 + 1) * (z1 - z0 + 1);
        var result = new FlightSpace(request, count);
        ServerLevel level = ((CraftWorld) world).getHandle();
        int missing = 0;
        int index = 0;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                var slice = result.slice(index++);
                if (TickThread.isTickThreadFor(level, x, z)) {
                    collect(level, request, slice, x, z, reach);
                } else {
                    missing++;
                }
            }
        }
        if (missing == 0) {
            ready.accept(result.seal());
            return;
        }
        dispatchMissingFlightChunks(scheduler, world, level, request, result, x0, x1, z0, z1, reach, missing, ready);
    }

    private static void dispatchMissingFlightChunks(
            AetherScheduler scheduler, World world, ServerLevel level, FlightSpace.Request request,
            FlightSpace result, int x0, int x1, int z0, int z1, int reach, int missing,
            java.util.function.Consumer<FlightSpace> ready
    ) {
        var left = new AtomicInteger(missing);
        int index = 0;
        for (int x = x0; x <= x1; x++) {
            for (int z = z0; z <= z1; z++) {
                var slice = result.slice(index++);
                if (TickThread.isTickThreadFor(level, x, z)) continue;
                int cx = x, cz = z;
                try {
                    scheduler.runAtChunk(world, cx, cz, () -> {
                        collect(level, request, slice, cx, cz, reach);
                        if (left.decrementAndGet() == 0) ready.accept(result.seal());
                    });
                } catch (RejectedExecutionException | IllegalStateException rejected) {
                    LOG.warn("Flight probe chunk ({}, {}) rejected; treating as blocked", cx, cz, rejected);
                    blockChunk(request, slice, cx, cz);
                    if (left.decrementAndGet() == 0) ready.accept(result.seal());
                }
            }
        }
    }

    private static void blockChunk(FlightSpace.Request r, FlightSpace.Slice slice, int cx, int cz) {
        double w = r.width() * 0.5;
        slice.add(cx * 16 - w, -Double.MAX_VALUE, cz * 16 - w,
                cx * 16 + 16 + w, Double.MAX_VALUE, cz * 16 + 16 + w);
    }

    private static void collect(ServerLevel level, FlightSpace.Request r, FlightSpace.Slice slice,
                                int cx, int cz, int reach) {
        LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
        if (chunk == null) {
            blockChunk(r, slice, cx, cz);
            return;
        }
        int baseX = cx << 4, baseZ = cz << 4;
        int minX = Math.max(baseX, r.x() - reach), maxX = Math.min(baseX + 15, r.x() + reach);
        int minZ = Math.max(baseZ, r.z() - reach), maxZ = Math.min(baseZ + 15, r.z() + reach);
        int reqMinY = r.y() - r.radius() - 1;
        int top = r.y() + r.radius() + (int) Math.ceil(r.height());
        int levelMinY = level.getMinY();
        if (reqMinY < levelMinY) {
            slice.add(minX, reqMinY - r.height(), minZ, maxX + 1, levelMinY, maxZ + 1);
            reqMinY = levelMinY;
        }
        collectSections(level, chunk, r, slice, minX, maxX, minZ, maxZ, reqMinY, top);
    }

    private static void collectSections(
            ServerLevel level, LevelChunk chunk, FlightSpace.Request r, FlightSpace.Slice slice,
            int minX, int maxX, int minZ, int maxZ, int startY, int top
    ) {
        LevelChunkSection[] sections = chunk.getSections();
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        double w = r.width() * 0.5, h = r.height();
        int[] origin = {0, 0, 0};
        Shapes.DoubleLineConsumer boxSink = (a, b, c, d, e, f) ->
                slice.add(origin[0] + a - w, origin[1] + b - h, origin[2] + c - w,
                        origin[0] + d + w, origin[1] + e, origin[2] + f + w);
        int startSec = Math.max(0, chunk.getSectionIndex(startY));
        int endSec = Math.min(sections.length - 1, chunk.getSectionIndex(top));
        for (int secIdx = startSec; secIdx <= endSec; secIdx++) {
            LevelChunkSection layer = sections[secIdx];
            if (layer.hasOnlyAir()) continue;
            int secBaseY = chunk.getSectionYFromSectionIndex(secIdx) << 4;
            int ly0 = Math.max(0, startY - secBaseY), ly1 = Math.min(15, top - secBaseY);
            for (int ly = ly0; ly <= ly1; ly++) {
                int wy = secBaseY + ly;
                for (int z = minZ; z <= maxZ; z++) {
                    int lz = z & 15;
                    for (int x = minX; x <= maxX; x++) {
                        addFastShape(level, layer.getBlockState(x & 15, ly, lz), slice, cursor, origin, boxSink, x, wy, z, w, h);
                    }
                }
            }
        }
    }

    private static void addFastShape(
            ServerLevel level, BlockState state, FlightSpace.Slice slice, BlockPos.MutableBlockPos cursor,
            int[] origin, Shapes.DoubleLineConsumer boxSink, int x, int y, int z, double w, double h
    ) {
        CollisionBlockState cbs = (CollisionBlockState) state;
        if (cbs.moonrise$emptyCollisionShape()) return;
        VoxelShape shape = cbs.moonrise$getConstantContextCollisionShape();
        if (shape == null) shape = state.getCollisionShape(level, cursor.set(x, y, z));
        AABB single = ((CollisionVoxelShape) shape).moonrise$getSingleAABBRepresentation();
        if (single != null) {
            slice.add(x + single.minX - w, y + single.minY - h, z + single.minZ - w,
                    x + single.maxX + w, y + single.maxY, z + single.maxZ + w);
            return;
        }
        origin[0] = x;
        origin[1] = y;
        origin[2] = z;
        shape.forAllBoxes(boxSink);
    }

    /** O(1) primitive bit lookup against a 27-bit passability mask; out-of-range coordinates return {@code true}. */
    @ZeroAlloc
    public static boolean testMask27(int centerX, int centerY, int centerZ, int mask27, int x, int y, int z) {
        int dx = x - centerX + 1;
        int dy = y - centerY + 1;
        int dz = z - centerZ + 1;
        if ((dx | dy | dz) < 0 || dx > 2 || dy > 2 || dz > 2) return true;
        return (mask27 & (1 << (dy * 9 + dz * 3 + dx))) != 0;
    }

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

    /** Checks whether a loaded chunk section on the owning thread contains only air. */
    @ZeroAlloc
    public static boolean isSectionOnlyAir(World world, int cx, int cz, int sectionY) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        if (!TickThread.isTickThreadFor(level, cx, cz)) return false;
        LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
        if (chunk == null) return false;
        LevelChunkSection[] sections = chunk.getSections();
        int idx = chunk.getSectionIndexFromSectionY(sectionY);
        if (idx < 0 || idx >= sections.length) return true;
        return sections[idx].hasOnlyAir();
    }

    /** Returns {@code true} when the loaded block at {@code (x, y, z)} owns a {@code BlockEntity}. */
    @ZeroAlloc
    public static boolean hasBlockEntityIfLoaded(World world, int x, int y, int z) {
        BlockState state = blockStateIfLoaded(((CraftWorld) world).getHandle(), x, y, z);
        return state != null && state.hasBlockEntity();
    }

    /** Returns the Bukkit {@link Material} at {@code (x, y, z)} without allocating a {@code CraftBlock}. */
    @ZeroAlloc
    public static @Nullable Material blockTypeIfLoaded(World world, int x, int y, int z) {
        BlockState state = blockStateIfLoaded(((CraftWorld) world).getHandle(), x, y, z);
        return state == null ? null : CraftBlockType.minecraftToBukkit(state.getBlock());
    }

    /** Returns the top collision Y of a loaded solid block, or {@code Double.NaN} if empty or unloaded. */
    public static double blockMaxYIfLoaded(World world, int x, int y, int z) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        BlockState state = blockStateIfLoaded(level, x, y, z);
        if (state == null || ((CollisionBlockState) state).moonrise$emptyCollisionShape()) return Double.NaN;
        if (((CollisionBlockState) state).moonrise$occludesFullBlock()) return y + 1.0;
        double localMax = state.getCollisionShape(level, new BlockPos(x, y, z)).max(Direction.Axis.Y);
        return Double.isFinite(localMax) && localMax > 0.0 ? y + localMax : Double.NaN;
    }

    @ZeroAlloc
    public static boolean areChunksLoaded(
            World world, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ
    ) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        int x0 = Math.min(minChunkX, maxChunkX), x1 = Math.max(minChunkX, maxChunkX);
        int z0 = Math.min(minChunkZ, maxChunkZ), z1 = Math.max(minChunkZ, maxChunkZ);
        if (!TickThread.isTickThreadFor(level, x0, z0, x1, z1)) return false;
        return ((ChunkSystemLevel) level).moonrise$areChunksLoaded(x0, z0, x1, z1);
    }

    /**
     * Synchronously samples a 27-bit passability mask for the 3x3x3 neighborhood around {@code (centerX, centerY, centerZ)}.
     * Uses the single-subchunk {@link LevelChunkSection#hasOnlyAir()} shortcut whenever all 27 blocks
     * lie inside one section, and treats unloaded or non-owned Folia chunks conservatively as non-passable.
     */
    @ZeroAlloc
    public static int samplePassabilityMask27(World world, int centerX, int centerY, int centerZ) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        int cx0 = (centerX - 1) >> 4, cx1 = (centerX + 1) >> 4;
        int cz0 = (centerZ - 1) >> 4, cz1 = (centerZ + 1) >> 4;
        int sy0 = (centerY - 1) >> 4, sy1 = (centerY + 1) >> 4;
        if (cx0 == cx1 && cz0 == cz1 && sy0 == sy1) {
            return sampleSingleSectionCube(level, centerX, centerY, centerZ, cx0, cz0, sy0);
        }
        int mask = 0;
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                mask |= sampleChunkSlice27(level, centerX, centerY, centerZ, cx, cz);
            }
        }
        return mask;
    }

    /**
     * Adaptive single-hop async 3x3x3 passability sampler.
     * Dispatches once to the center chunk; on Paper and single-region Folia neighborhoods (including
     * cross-chunk corners owned by the same thread), completes immediately with zero extra tasks or atomics.
     * Only when corners belong to distinct Folia regions does it dispatch backfill reads and OR-merge them.
     */
    public static void samplePassabilityMask27Async(
            AetherScheduler scheduler, World world, int centerX, int centerY, int centerZ, IntConsumer callback
    ) {
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(callback, "callback");
        int cx0 = (centerX - 1) >> 4, cx1 = (centerX + 1) >> 4;
        int cz0 = (centerZ - 1) >> 4, cz1 = (centerZ + 1) >> 4;
        scheduler.runAtChunk(world, centerX >> 4, centerZ >> 4, () -> {
            if (cx0 == cx1 && cz0 == cz1) {
                callback.accept(samplePassabilityMask27(world, centerX, centerY, centerZ));
                return;
            }
            sampleCrossChunkAdaptive(scheduler, world, centerX, centerY, centerZ, cx0, cx1, cz0, cz1, callback);
        });
    }

    private static void sampleCrossChunkAdaptive(
            AetherScheduler scheduler, World world, int centerX, int centerY, int centerZ,
            int cx0, int cx1, int cz0, int cz1, IntConsumer callback
    ) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        int localMask = 0;
        int missingBits = 0;
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                int slot = ((cx - cx0) << 1) | (cz - cz0);
                if (TickThread.isTickThreadFor(level, cx, cz)) {
                    localMask |= sampleOwnedChunkSlice27(level, centerX, centerY, centerZ, cx, cz);
                } else {
                    missingBits |= (1 << slot);
                }
            }
        }
        if (missingBits == 0) {
            callback.accept(localMask);
            return;
        }
        dispatchMissingCorners(scheduler, world, centerX, centerY, centerZ, cx0, cx1, cz0, cz1, localMask, missingBits, callback);
    }

    private static void dispatchMissingCorners(
            AetherScheduler scheduler, World world, int centerX, int centerY, int centerZ,
            int cx0, int cx1, int cz0, int cz1, int initialMask, int missingBits, IntConsumer callback
    ) {
        AtomicInteger merged = new AtomicInteger(initialMask);
        AtomicInteger remaining = new AtomicInteger(Integer.bitCount(missingBits));
        ServerLevel level = ((CraftWorld) world).getHandle();
        for (int cx = cx0; cx <= cx1; cx++) {
            for (int cz = cz0; cz <= cz1; cz++) {
                int slot = ((cx - cx0) << 1) | (cz - cz0);
                if ((missingBits & (1 << slot)) == 0) continue;
                int targetCx = cx, targetCz = cz;
                scheduler.runAtChunk(world, targetCx, targetCz, () -> {
                    int part = sampleOwnedChunkSlice27(level, centerX, centerY, centerZ, targetCx, targetCz);
                    int combined = merged.accumulateAndGet(part, (a, b) -> a | b);
                    if (remaining.decrementAndGet() == 0) callback.accept(combined);
                });
            }
        }
    }

    private static int sampleSingleSectionCube(
            ServerLevel level, int centerX, int centerY, int centerZ, int cx, int cz, int sectionY
    ) {
        if (!TickThread.isTickThreadFor(level, cx, cz)) return 0;
        LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
        if (chunk == null) return 0;
        LevelChunkSection[] sections = chunk.getSections();
        int secIdx = chunk.getSectionIndexFromSectionY(sectionY);
        if (secIdx < 0 || secIdx >= sections.length) return ALL_PASSABLE_MASK_27;
        LevelChunkSection section = sections[secIdx];
        if (section.hasOnlyAir()) return ALL_PASSABLE_MASK_27;
        int lx0 = (centerX - 1) & 15, ly0 = (centerY - 1) & 15, lz0 = (centerZ - 1) & 15;
        int mask = 0;
        int bit = 1;
        for (int dy = 0; dy < 3; dy++) {
            int ly = ly0 + dy;
            for (int dz = 0; dz < 3; dz++) {
                int lz = lz0 + dz;
                for (int dx = 0; dx < 3; dx++) {
                    if (((CollisionBlockState) section.getBlockState(lx0 + dx, ly, lz)).moonrise$emptyCollisionShape()) {
                        mask |= bit;
                    }
                    bit <<= 1;
                }
            }
        }
        return mask;
    }

    private static int sampleChunkSlice27(
            ServerLevel level, int centerX, int centerY, int centerZ, int cx, int cz
    ) {
        if (!TickThread.isTickThreadFor(level, cx, cz)) return 0;
        return sampleOwnedChunkSlice27(level, centerX, centerY, centerZ, cx, cz);
    }

    private static int sampleOwnedChunkSlice27(
            ServerLevel level, int centerX, int centerY, int centerZ, int cx, int cz
    ) {
        LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
        if (chunk == null) return 0;
        LevelChunkSection[] sections = chunk.getSections();
        int mask = 0;
        for (int dy = 0; dy < 3; dy++) {
            int wy = centerY - 1 + dy;
            int secIdx = chunk.getSectionIndex(wy);
            LevelChunkSection section = (secIdx >= 0 && secIdx < sections.length) ? sections[secIdx] : null;
            boolean allAir = section == null || section.hasOnlyAir();
            mask |= sampleChunkLayer(section, allAir, centerX, wy & 15, centerZ, cx, cz, dy * 9);
        }
        return mask;
    }

    private static int sampleChunkLayer(
            @Nullable LevelChunkSection section, boolean allAir,
            int centerX, int ly, int centerZ, int cx, int cz, int rowBaseBit
    ) {
        int mask = 0;
        for (int dz = 0; dz < 3; dz++) {
            int wz = centerZ - 1 + dz;
            if ((wz >> 4) != cz) continue;
            int lz = wz & 15;
            int zBase = rowBaseBit + dz * 3;
            for (int dx = 0; dx < 3; dx++) {
                int wx = centerX - 1 + dx;
                if ((wx >> 4) != cx) continue;
                if (allAir || ((CollisionBlockState) section.getBlockState(wx & 15, ly, lz)).moonrise$emptyCollisionShape()) {
                    mask |= (1 << (zBase + dx));
                }
            }
        }
        return mask;
    }

    private static @Nullable BlockState blockStateIfLoaded(ServerLevel level, int x, int y, int z) {
        int cx = x >> 4, cz = z >> 4;
        if (!TickThread.isTickThreadFor(level, cx, cz)) return null;
        LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
        return chunk != null ? ((GetBlockChunk) chunk).moonrise$getBlock(x, y, z) : null;
    }
}
