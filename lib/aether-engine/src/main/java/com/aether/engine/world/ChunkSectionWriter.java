package com.aether.engine.world;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.NewChunkHolder;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.engine.internal.NativePacketAccess;
import it.unimi.dsi.fastutil.shorts.Short2ObjectMap;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundChunksBiomesPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.levelgen.Heightmap;
import org.bukkit.block.data.BlockData;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Package-private direct NMS {@link LevelChunkSection} writer, {@link BlockEntity} restorer,
 * and Anti-Xray-safe viewer notifier.
 */
@RegionThreadOnly
final class ChunkSectionWriter {

    private static final int FULL_CHUNK_PACKET_THRESHOLD = 128;
    private static final long MAX_BLOCK_ENTITY_NBT_BYTES = 2_097_152L;
    private static final Heightmap.Types[] TRACKED_HEIGHTMAPS = {
            Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
            Heightmap.Types.OCEAN_FLOOR,
            Heightmap.Types.WORLD_SURFACE
    };
    private static final Set<Heightmap.Types> TRACKED_HEIGHTMAP_SET = Set.of(TRACKED_HEIGHTMAPS);

    private ChunkSectionWriter() {}

    static int applyChunkEdits(
            ServerLevel level, LevelChunk chunk, BlockEditBatch.ChunkEdits edits,
            boolean emitSectionPackets, NativePacketAccess packets
    ) {
        TickThread.ensureTickThread(level, edits.chunkX, edits.chunkZ, "ChunkSectionWriter must run on owning region tick thread");
        Heightmap[] heightmaps = resolveHeightmaps(chunk);
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        boolean preferDelta = emitSectionPackets
                && edits.blockEntityCount == 0
                && edits.blockCount <= FULL_CHUNK_PACKET_THRESHOLD;
        List<Packet<? super ClientGamePacketListener>> deltaPackets = preferDelta ? new ArrayList<>(edits.sections.size()) : null;
        int written = applyAllSections(level, chunk, edits, heightmaps, cursor, deltaPackets);
        if (written > 0) {
            chunk.markUnsaved();
            if (emitSectionPackets) broadcastChunkDelta(level, chunk, deltaPackets, packets);
        }
        return written;
    }

    static void discardNonPlayers(ServerLevel level, LevelChunk chunk) {
        TickThread.ensureTickThread(level, chunk.getPos().x(), chunk.getPos().z(),
                "ChunkSectionWriter#discardNonPlayers must run on owning region tick thread");
        ChunkEntitySlices slices = ((ChunkSystemLevel) level).moonrise$getEntityLookup()
                .getChunk(chunk.getPos().x(), chunk.getPos().z());
        if (slices == null || slices.isEmpty()) return;
        for (Entity entity : slices.getAllEntities()) {
            if (!(entity instanceof ServerPlayer)) entity.discard(EntityRemoveEvent.Cause.PLUGIN);
        }
    }

    static int clearLoadedChunk(ServerLevel level, LevelChunk chunk, @Nullable Holder<Biome> resetBiome) {
        int cx = chunk.getPos().x(), cz = chunk.getPos().z();
        TickThread.ensureTickThread(level, cx, cz, "ChunkSectionWriter#clearLoadedChunk must run on owning region tick thread");
        LevelChunkSection[] sections = chunk.getSections();
        PalettedContainerFactory factory = level.palettedContainerFactory();
        int clearedSections = 0;
        if (!chunk.getBlockEntities().isEmpty()) {
            for (BlockPos bePos : List.copyOf(chunk.getBlockEntities().keySet())) chunk.removeBlockEntity(bePos);
        }
        for (int secIdx = 0; secIdx < sections.length; secIdx++) {
            if (clearSection(level, chunk, sections, factory, secIdx, resetBiome)) clearedSections++;
        }
        if (clearedSections > 0) Heightmap.primeHeightmaps(chunk, TRACKED_HEIGHTMAP_SET);
        if (clearedSections > 0 || (resetBiome != null && sections.length > 0)) chunk.markUnsaved();
        return clearedSections * 4096;
    }

    private static boolean clearSection(
            ServerLevel level, LevelChunk chunk, LevelChunkSection[] sections,
            PalettedContainerFactory factory, int secIdx, @Nullable Holder<Biome> resetBiome
    ) {
        LevelChunkSection section = sections[secIdx];
        boolean air = section.hasOnlyAir();
        if (air && (resetBiome == null || isUniformBiome(section.getBiomes(), resetBiome))) return false;
        PalettedContainer<Holder<Biome>> nextBiomes = resetBiome == null
                ? section.getBiomes().copy()
                : factory.createForBiomes();
        int sectionY = chunk.getSectionYFromSectionIndex(secIdx);
        LevelChunkSection nextSection = new LevelChunkSection(
                factory.createForBlockStates(level, chunk.getPos(), sectionY), nextBiomes);
        if (resetBiome != null && !isUniformBiome(nextBiomes, resetBiome)) {
            nextSection.fillBiomesFromNoise((lx, ly, lz) -> resetBiome, 0, 0, 0);
        }
        sections[secIdx] = nextSection;
        return !air;
    }

    static boolean isUniformBiome(PalettedContainerRO<Holder<Biome>> container, Holder<Biome> target) {
        return container.bitsPerEntry() == 0 && target.equals(container.get(0, 0, 0));
    }

    static void broadcastBiomes(ServerLevel level, LevelChunk chunk, NativePacketAccess packets) {
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            fillChunkViewers(level, chunk.getPos().x(), chunk.getPos().z(), packets, targets);
            if (!targets.isEmpty()) packets.broadcastPacket(targets, ClientboundChunksBiomesPacket.forChunks(List.of(chunk)));
        } finally {
            packets.releaseConnectionScratch(targets);
        }
    }

    static void broadcastFullChunk(ServerLevel level, LevelChunk chunk, NativePacketAccess packets) {
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            fillChunkViewers(level, chunk.getPos().x(), chunk.getPos().z(), packets, targets);
            if (targets.isEmpty()) return;
            // modifyBlocks = true preserves Paper Anti-Xray obfuscation (no-op when Anti-Xray is disabled)
            ClientboundLevelChunkWithLightPacket pkt = new ClientboundLevelChunkWithLightPacket(
                    chunk, level.getLightEngine(), null, null, true
            );
            packets.broadcastPacket(targets, pkt);
        } finally {
            packets.releaseConnectionScratch(targets);
        }
    }

    private static int applyAllSections(
            ServerLevel level, LevelChunk chunk, BlockEditBatch.ChunkEdits edits, Heightmap[] heightmaps,
            BlockPos.MutableBlockPos cursor, @Nullable List<Packet<? super ClientGamePacketListener>> deltaPackets
    ) {
        LevelChunkSection[] sections = chunk.getSections();
        int chunkMinX = edits.chunkX << 4, chunkMinZ = edits.chunkZ << 4;
        int written = 0;
        for (var secEntry : edits.sections.int2ObjectEntrySet()) {
            int sectionY = secEntry.getIntKey();
            int secIdx = chunk.getSectionIndexFromSectionY(sectionY);
            if (secIdx < 0 || secIdx >= sections.length) continue;
            Short2ObjectOpenHashMap<BlockState> nmsDelta = deltaPackets != null
                    ? new Short2ObjectOpenHashMap<>(secEntry.getValue().size()) : null;
            written += writeSection(
                    level, chunk, sections[secIdx], heightmaps, cursor,
                    chunkMinX, sectionY << 4, chunkMinZ,
                    secEntry.getValue(), edits.blockEntitiesForSection(sectionY), nmsDelta
            );
            if (nmsDelta != null && !nmsDelta.isEmpty()) {
                deltaPackets.add(new ClientboundSectionBlocksUpdatePacket(SectionPos.of(edits.chunkX, sectionY, edits.chunkZ), nmsDelta));
            }
        }
        return written;
    }

    private static int writeSection(
            ServerLevel level, LevelChunk chunk, LevelChunkSection section, Heightmap[] heightmaps,
            BlockPos.MutableBlockPos cursor, int chunkMinX, int baseY, int chunkMinZ,
            Short2ObjectOpenHashMap<BlockData> edits,
            @Nullable Short2ObjectOpenHashMap<byte[]> beMap,
            @Nullable Short2ObjectMap<BlockState> nmsDeltaOut
    ) {
        int written = 0;
        for (var it = edits.short2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            var entry = it.next();
            short packed = entry.getShortKey();
            int lx = BlockEditBatch.unpackLocalX(packed);
            int ly = BlockEditBatch.unpackLocalY(packed);
            int lz = BlockEditBatch.unpackLocalZ(packed);
            BlockState next = ((CraftBlockData) entry.getValue()).getState();
            BlockState prev = section.setBlockState(lx, ly, lz, next, false);
            byte[] beNbt = beMap != null ? beMap.get(packed) : null;
            if (prev == next && beNbt == null) continue;
            int worldX = chunkMinX + lx, worldY = baseY + ly, worldZ = chunkMinZ + lz;
            syncBlockEntity(level, chunk, cursor, worldX, worldY, worldZ, prev, next, beNbt);
            for (Heightmap hm : heightmaps) hm.update(lx, worldY, lz, next);
            if (nmsDeltaOut != null) nmsDeltaOut.put(packed, next);
            written++;
        }
        return written;
    }

    private static void syncBlockEntity(
            ServerLevel level, LevelChunk chunk, BlockPos.MutableBlockPos cursor,
            int wx, int wy, int wz, BlockState prev, BlockState next, byte @Nullable [] nbtBytes
    ) {
        if (prev.hasBlockEntity()) {
            cursor.set(wx, wy, wz);
            chunk.removeBlockEntity(cursor);
        }
        if (next.hasBlockEntity()) {
            BlockPos pos = new BlockPos(wx, wy, wz);
            BlockEntity be;
            if (nbtBytes != null) {
                CompoundTag tag = decodeBlockEntityTag(nbtBytes, wx, wy, wz);
                be = BlockEntity.loadStatic(pos, next, tag, level.registryAccess());
            } else if (next.getBlock() instanceof EntityBlock entityBlock) {
                be = entityBlock.newBlockEntity(pos, next);
            } else {
                be = null;
            }
            if (be != null) chunk.setBlockEntity(be);
        }
    }

    private static CompoundTag decodeBlockEntityTag(byte[] bytes, int wx, int wy, int wz) {
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes))) {
            CompoundTag tag = NbtIo.read(dis, NbtAccounter.create(MAX_BLOCK_ENTITY_NBT_BYTES));
            tag.putInt("x", wx);
            tag.putInt("y", wy);
            tag.putInt("z", wz);
            return tag;
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed decoding BlockEntity NBT", ex);
        }
    }

    private static void broadcastChunkDelta(
            ServerLevel level, LevelChunk chunk,
            @Nullable List<Packet<? super ClientGamePacketListener>> deltaPackets, NativePacketAccess packets
    ) {
        if (deltaPackets == null) {
            broadcastFullChunk(level, chunk, packets);
            return;
        }
        if (deltaPackets.isEmpty()) return;
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            fillChunkViewers(level, chunk.getPos().x(), chunk.getPos().z(), packets, targets);
            if (targets.isEmpty()) return;
            if (deltaPackets.size() == 1) packets.broadcastPacket(targets, deltaPackets.get(0));
            else packets.broadcastAtomicBundle(targets, deltaPackets);
        } finally {
            packets.releaseConnectionScratch(targets);
        }
    }

    private static void fillChunkViewers(
            ServerLevel level, int cx, int cz, NativePacketAccess packets, List<Connection> out
    ) {
        ChunkSystemServerLevel sys = (ChunkSystemServerLevel) level;
        NewChunkHolder nch = sys.moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(cx, cz);
        ChunkHolder vanilla = nch != null ? nch.vanillaChunkHolder : null;
        if (vanilla == null || !vanilla.moonrise$hasChunkBeenSent()) return;
        ReferenceList<ServerPlayer> players = sys.moonrise$getNearbyPlayers()
                .getPlayersByChunk(cx, cz, NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        if (players == null) return;
        Object[] raw = players.getRawDataUnchecked();
        for (int i = 0, n = players.size(); i < n; i++) {
            ServerPlayer sp = (ServerPlayer) raw[i];
            if (sp == null || !vanilla.moonrise$hasChunkBeenSent(sp)) continue;
            Connection conn = sp.connection != null ? sp.connection.connection : null;
            if (conn != null && packets.isPlayReady(conn)) out.add(conn);
        }
    }

    private static Heightmap[] resolveHeightmaps(LevelChunk chunk) {
        Heightmap[] out = new Heightmap[TRACKED_HEIGHTMAPS.length];
        for (int i = 0; i < TRACKED_HEIGHTMAPS.length; i++) {
            out[i] = chunk.getOrCreateHeightmapUnprimed(TRACKED_HEIGHTMAPS[i]);
        }
        return out;
    }
}
