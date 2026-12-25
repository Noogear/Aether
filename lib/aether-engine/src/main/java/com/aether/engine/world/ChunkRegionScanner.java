package com.aether.engine.world;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.block_counting.BlockCountingChunkSection;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.block.CraftBlockType;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.function.ObjIntConsumer;

/**
 * Section-level chunk scanner and live template capturer operating
 * directly by NMS {@link LevelChunkSection}, Moonrise {@link BlockCountingChunkSection}, and
 * {@link BlockEntity#saveWithFullMetadata}.
 */
@HotPath
@RegionThreadOnly
public final class ChunkRegionScanner {

    /** True O(sections) metadata summary (zero per-block iteration). */
    public record ChunkSummary(int nonAirSections, int tickingBlocks, boolean hasSpecialColliders) {}

    /** Normalized inclusive 3D block bounding box for region capture. */
    public record RegionBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public RegionBox {
            int x0 = Math.min(minX, maxX), x1 = Math.max(minX, maxX);
            int y0 = Math.min(minY, maxY), y1 = Math.max(minY, maxY);
            int z0 = Math.min(minZ, maxZ), z1 = Math.max(minZ, maxZ);
            minX = x0;
            maxX = x1;
            minY = y0;
            maxY = y1;
            minZ = z0;
            maxZ = z1;
        }
    }

    private record CaptureCtx(
            ServerLevel level, RegionBox box, BlockPos.MutableBlockPos cursor,
            Reference2ObjectOpenHashMap<BlockState, String> stateCache, ChunkTemplate.Builder out
    ) {}

    private ChunkRegionScanner() {}

    /** True O(sections) chunk summary using {@link LevelChunkSection#hasOnlyAir()} and Moonrise block counters. */
    public static ChunkSummary summarizeLoadedChunk(World world, int chunkX, int chunkZ) {
        LevelChunk chunk = findLoadedChunk(world, chunkX, chunkZ);
        if (chunk == null) {
            return new ChunkSummary(0, 0, false);
        }
        int nonAirSections = 0;
        int ticking = 0;
        boolean special = false;
        for (LevelChunkSection section : chunk.getSections()) {
            if (section.hasOnlyAir()) continue;
            nonAirSections++;
            BlockCountingChunkSection counting = section;
            ticking += counting.moonrise$getTickingBlockList().size();
            special |= counting.moonrise$hasSpecialCollidingBlocks();
        }
        return new ChunkSummary(nonAirSections, ticking, special);
    }

    /** Counts every non-air {@link Material} in a loaded chunk skipping void/air sections in O(1) via palette counts. */
    public static int scanChunkMaterials(World world, int chunkX, int chunkZ, ObjIntConsumer<Material> consumer) {
        Objects.requireNonNull(consumer, "consumer");
        LevelChunk chunk = findLoadedChunk(world, chunkX, chunkZ);
        if (chunk == null) return 0;
        Reference2IntOpenHashMap<net.minecraft.world.level.block.Block> counts = new Reference2IntOpenHashMap<>(32);
        int[] total = {0};
        for (LevelChunkSection section : chunk.getSections()) {
            if (section.hasOnlyAir()) continue;
            section.getStates().count((state, count) -> {
                if (!state.isAir()) {
                    counts.addTo(state.getBlock(), count);
                    total[0] += count;
                }
            });
        }
        for (var it = counts.reference2IntEntrySet().fastIterator(); it.hasNext(); ) {
            var entry = it.next();
            consumer.accept(CraftBlockType.minecraftToBukkit(entry.getKey()), entry.getIntValue());
        }
        return total[0];
    }

    /** Reads raw quart cells in Y, Z, X order on the chunk's owning thread. */
    public static org.bukkit.block.Biome[] captureBiomes(World world, int chunkX, int chunkZ) {
        LevelChunk chunk = requireLoadedChunk(world, chunkX, chunkZ, "Chunk unloaded during biome capture");
        int start = world.getMinHeight() >> 2;
        var cells = new org.bukkit.block.Biome[(world.getMaxHeight() - world.getMinHeight()) * 4];
        net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome> lastHolder = null;
        org.bukkit.block.Biome lastBiome = null;
        for (int i = 0; i < cells.length; i++) {
            var holder = chunk.getNoiseBiome(i & 3, start + (i >> 4), (i >> 2) & 3);
            if (!holder.equals(lastHolder)) {
                lastHolder = holder;
                lastBiome = org.bukkit.craftbukkit.block.CraftBiome.minecraftHolderToBukkit(holder);
            }
            cells[i] = lastBiome;
        }
        return cells;
    }

    /** Captures a live 3D region (both block states and BlockEntity NBT such as chests/signs) into a {@link ChunkTemplate}. */
    public static ChunkTemplate captureRegion(World world, RegionBox box, int originX, int originY, int originZ) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(box, "box");
        ServerLevel level = ((CraftWorld) world).getHandle();
        ChunkTemplate.Builder builder = ChunkTemplate.builder(
                box.maxX() - box.minX() + 1, box.maxY() - box.minY() + 1, box.maxZ() - box.minZ() + 1,
                originX - box.minX(), originY - box.minY(), originZ - box.minZ()
        );
        CaptureCtx ctx = new CaptureCtx(level, box, new BlockPos.MutableBlockPos(), new Reference2ObjectOpenHashMap<>(64), builder);
        for (int cx = box.minX() >> 4; cx <= (box.maxX() >> 4); cx++) {
            for (int cz = box.minZ() >> 4; cz <= (box.maxZ() >> 4); cz++) {
                TickThread.ensureTickThread(level, cx, cz, "ChunkRegionScanner#captureRegion must run on region tick thread");
                LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
                if (chunk == null) {
                    throw new IllegalStateException("Chunk unloaded during region capture: (" + cx + ", " + cz + ")");
                }
                captureChunkSlice(ctx, chunk);
            }
        }
        return builder.build();
    }

    private static @Nullable LevelChunk findLoadedChunk(World world, int chunkX, int chunkZ) {
        Objects.requireNonNull(world, "world");
        ServerLevel level = ((CraftWorld) world).getHandle();
        TickThread.ensureTickThread(level, chunkX, chunkZ, "ChunkRegionScanner must run on owning region tick thread");
        return ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(chunkX, chunkZ);
    }

    private static LevelChunk requireLoadedChunk(World world, int chunkX, int chunkZ, String message) {
        LevelChunk chunk = findLoadedChunk(world, chunkX, chunkZ);
        if (chunk == null) throw new IllegalStateException(message);
        return chunk;
    }

    private static void captureChunkSlice(CaptureCtx ctx, LevelChunk chunk) {
        RegionBox box = ctx.box();
        int chunkMinX = chunk.getPos().x() << 4, chunkMinZ = chunk.getPos().z() << 4;
        int sx0 = Math.max(box.minX(), chunkMinX), sx1 = Math.min(box.maxX(), chunkMinX + 15);
        int sz0 = Math.max(box.minZ(), chunkMinZ), sz1 = Math.min(box.maxZ(), chunkMinZ + 15);
        LevelChunkSection[] sections = chunk.getSections();
        for (int y = box.minY(); y <= box.maxY(); y++) {
            int secIdx = chunk.getSectionIndex(y);
            if (secIdx < 0 || secIdx >= sections.length) continue;
            LevelChunkSection section = sections[secIdx];
            if (section.hasOnlyAir()) continue;
            captureSectionRow(ctx, chunk, section, y, sx0, sx1, sz0, sz1);
        }
    }

    private static void captureSectionRow(
            CaptureCtx ctx, LevelChunk chunk, LevelChunkSection section, int y, int sx0, int sx1, int sz0, int sz1
    ) {
        RegionBox box = ctx.box();
        int ly = y & 15;
        for (int z = sz0; z <= sz1; z++) {
            for (int x = sx0; x <= sx1; x++) {
                BlockState state = section.getBlockState(x & 15, ly, z & 15);
                if (state.isAir()) continue;
                String serialized = ctx.stateCache().get(state);
                if (serialized == null) {
                    serialized = CraftBlockData.createData(state).getAsString();
                    ctx.stateCache().put(state, serialized);
                }
                ctx.out().set(x - box.minX(), y - box.minY(), z - box.minZ(), serialized);
                if (state.hasBlockEntity()) {
                    ctx.cursor().set(x, y, z);
                    BlockEntity be = chunk.getBlockEntity(ctx.cursor());
                    if (be != null) {
                        ctx.out().setBlockEntityNbt(x - box.minX(), y - box.minY(), z - box.minZ(), encodeBlockEntity(ctx.level(), be));
                    }
                }
            }
        }
    }

    private static byte[] encodeBlockEntity(ServerLevel level, BlockEntity be) {
        CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
        tag.remove("x");
        tag.remove("y");
        tag.remove("z");
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            NbtIo.write(tag, dos);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed encoding BlockEntity NBT", ex);
        }
        return baos.toByteArray();
    }
}
