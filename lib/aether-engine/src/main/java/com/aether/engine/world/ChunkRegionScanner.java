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

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.function.ObjIntConsumer;

/**
 * Zero-Bukkit-{@code Block}-wrapper section-level chunk scanner and live template capturer powered
 * directly by NMS {@link LevelChunkSection}, Moonrise {@link BlockCountingChunkSection}, and
 * {@link BlockEntity#saveWithFullMetadata}.
 */
@HotPath
@RegionThreadOnly
public final class ChunkRegionScanner {

    /** True O(sections) metadata summary (zero per-block iteration). */
    public record ChunkSummary(int nonAirSections, int tickingBlocks, boolean hasSpecialColliders) {}

    private ChunkRegionScanner() {}

    /** True O(sections) chunk summary using {@link LevelChunkSection#hasOnlyAir()} and Moonrise block counters. */
    public static ChunkSummary summarizeLoadedChunk(World world, int chunkX, int chunkZ) {
        LevelChunk chunk = requireLoadedChunk(world, chunkX, chunkZ);
        if (chunk == null) {
            return new ChunkSummary(0, 0, false);
        }
        int nonAirSections = 0;
        int ticking = 0;
        boolean special = false;
        for (LevelChunkSection section : chunk.getSections()) {
            if (section == null || section.hasOnlyAir()) continue;
            nonAirSections++;
            BlockCountingChunkSection counting = section;
            ticking += counting.moonrise$getTickingBlockList().size();
            special |= counting.moonrise$hasSpecialCollidingBlocks();
        }
        return new ChunkSummary(nonAirSections, ticking, special);
    }

    /** Counts every non-air {@link Material} in a loaded chunk skipping void/air sections in O(1). */
    public static int scanChunkMaterials(World world, int chunkX, int chunkZ, ObjIntConsumer<Material> consumer) {
        Objects.requireNonNull(consumer, "consumer");
        LevelChunk chunk = requireLoadedChunk(world, chunkX, chunkZ);
        if (chunk == null) return 0;
        Reference2IntOpenHashMap<Material> counts = new Reference2IntOpenHashMap<>(32);
        int total = 0;
        for (LevelChunkSection section : chunk.getSections()) {
            if (section == null || section.hasOnlyAir()) continue;
            total += accumulateSection(section, counts);
        }
        for (var it = counts.reference2IntEntrySet().fastIterator(); it.hasNext(); ) {
            var entry = it.next();
            consumer.accept(entry.getKey(), entry.getIntValue());
        }
        return total;
    }

    /** Captures a live 3D region (both block states and BlockEntity NBT such as chests/signs) into a {@link ChunkTemplate}. */
    public static ChunkTemplate captureRegion(
            World world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
            int originX, int originY, int originZ
    ) {
        Objects.requireNonNull(world, "world");
        ServerLevel level = ((CraftWorld) world).getHandle();
        int x0 = Math.min(minX, maxX), x1 = Math.max(minX, maxX);
        int y0 = Math.min(minY, maxY), y1 = Math.max(minY, maxY);
        int z0 = Math.min(minZ, maxZ), z1 = Math.max(minZ, maxZ);
        ChunkTemplate.Builder builder = ChunkTemplate.builder(
                x1 - x0 + 1, y1 - y0 + 1, z1 - z0 + 1,
                originX - x0, originY - y0, originZ - z0
        );
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        Reference2ObjectOpenHashMap<BlockState, String> stateCache = new Reference2ObjectOpenHashMap<>(64);
        for (int cx = x0 >> 4; cx <= (x1 >> 4); cx++) {
            for (int cz = z0 >> 4; cz <= (z1 >> 4); cz++) {
                TickThread.ensureTickThread(level, cx, cz, "ChunkRegionScanner#captureRegion must run on region tick thread");
                LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
                if (chunk != null) captureChunkSlice(level, chunk, cursor, stateCache, x0, y0, z0, x1, y1, z1, builder);
            }
        }
        return builder.build();
    }

    private static LevelChunk requireLoadedChunk(World world, int chunkX, int chunkZ) {
        Objects.requireNonNull(world, "world");
        ServerLevel level = ((CraftWorld) world).getHandle();
        TickThread.ensureTickThread(level, chunkX, chunkZ, "ChunkRegionScanner must run on owning region tick thread");
        return ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(chunkX, chunkZ);
    }

    private static int accumulateSection(LevelChunkSection section, Reference2IntOpenHashMap<Material> counts) {
        int total = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState state = section.getBlockState(x, y, z);
                    if (state.isAir()) continue;
                    counts.addTo(CraftBlockType.minecraftToBukkit(state.getBlock()), 1);
                    total++;
                }
            }
        }
        return total;
    }

    private static void captureChunkSlice(
            ServerLevel level, LevelChunk chunk, BlockPos.MutableBlockPos cursor,
            Reference2ObjectOpenHashMap<BlockState, String> stateCache,
            int x0, int y0, int z0, int x1, int y1, int z1, ChunkTemplate.Builder out
    ) {
        int chunkMinX = chunk.getPos().x() << 4, chunkMinZ = chunk.getPos().z() << 4;
        int sx0 = Math.max(x0, chunkMinX), sx1 = Math.min(x1, chunkMinX + 15);
        int sz0 = Math.max(z0, chunkMinZ), sz1 = Math.min(z1, chunkMinZ + 15);
        LevelChunkSection[] sections = chunk.getSections();
        for (int y = y0; y <= y1; y++) {
            int secIdx = chunk.getSectionIndex(y);
            if (secIdx < 0 || secIdx >= sections.length) continue;
            LevelChunkSection section = sections[secIdx];
            if (section == null || section.hasOnlyAir()) continue;
            captureSectionRow(level, chunk, section, cursor, stateCache, x0, y0, z0, y, sx0, sx1, sz0, sz1, out);
        }
    }

    private static void captureSectionRow(
            ServerLevel level, LevelChunk chunk, LevelChunkSection section, BlockPos.MutableBlockPos cursor,
            Reference2ObjectOpenHashMap<BlockState, String> stateCache,
            int x0, int y0, int z0, int y, int sx0, int sx1, int sz0, int sz1, ChunkTemplate.Builder out
    ) {
        int ly = y & 15;
        for (int z = sz0; z <= sz1; z++) {
            for (int x = sx0; x <= sx1; x++) {
                BlockState state = section.getBlockState(x & 15, ly, z & 15);
                if (state.isAir()) continue;
                String serialized = stateCache.get(state);
                if (serialized == null) {
                    serialized = CraftBlockData.createData(state).getAsString();
                    stateCache.put(state, serialized);
                }
                out.set(x - x0, y - y0, z - z0, serialized);
                if (state.hasBlockEntity()) {
                    cursor.set(x, y, z);
                    BlockEntity be = chunk.getBlockEntity(cursor);
                    if (be != null) out.setBlockEntityNbt(x - x0, y - y0, z - z0, encodeBlockEntity(level, be));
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
