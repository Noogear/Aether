package com.aether.engine.world;

import ca.spottedleaf.moonrise.common.util.TickThread;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.bukkit.craftbukkit.block.CraftBiome;
import org.jspecify.annotations.Nullable;

/**
 * Package-private lock-free NMS biome writer using {@link LevelChunkSection#fillBiomesFromNoise}
 * and {@link PalettedContainerRO#copy()} to eliminate per-cell {@code PalettedContainer} monitor locks
 * and unnecessary Bukkit {@link org.bukkit.block.Biome} registry conversions.
 */
@RegionThreadOnly
final class ChunkBiomeWriter {

    private ChunkBiomeWriter() {}

    static boolean fillBiomes(
            ServerLevel level, LevelChunk chunk, Holder<Biome> holder,
            @Nullable RegionBox box, @Nullable NativePacketAccess packets
    ) {
        int cx = chunk.getPos().x(), cz = chunk.getPos().z();
        TickThread.ensureTickThread(level, cx, cz, "ChunkBiomeWriter#fillBiomes must run on owning region tick thread");
        int chunkQx0 = cx << 2, chunkQz0 = cz << 2;
        int minQy = level.getMinY() >> 2;
        int maxQy = (level.getMinY() + level.getHeight() - 1) >> 2;
        int x0 = chunkQx0, x1 = chunkQx0 + 3, z0 = chunkQz0, z1 = chunkQz0 + 3;
        int y0 = minQy, y1 = maxQy;
        if (box != null) {
            x0 = Math.max(x0, box.minX() >> 2);
            x1 = Math.min(x1, box.maxX() >> 2);
            z0 = Math.max(z0, box.minZ() >> 2);
            z1 = Math.min(z1, box.maxZ() >> 2);
            y0 = Math.max(y0, box.minY() >> 2);
            y1 = Math.min(y1, box.maxY() >> 2);
            if (x0 > x1 || z0 > z1 || y0 > y1) return false;
        }
        boolean fullXZ = (x0 == chunkQx0 && x1 == chunkQx0 + 3 && z0 == chunkQz0 && z1 == chunkQz0 + 3);
        boolean changed = writeSections(chunk, holder, chunkQx0, chunkQz0, x0, x1, y0, y1, z0, z1, fullXZ);
        if (changed) {
            chunk.markUnsaved();
            if (packets != null) ChunkSectionWriter.broadcastBiomes(level, chunk, packets);
        }
        return changed;
    }

    private static boolean writeSections(
            LevelChunk chunk, Holder<Biome> holder, int chunkQx0, int chunkQz0,
            int x0, int x1, int y0, int y1, int z0, int z1, boolean fullXZ
    ) {
        LevelChunkSection[] sections = chunk.getSections();
        int startSec = Math.max(0, chunk.getSectionIndexFromSectionY(y0 >> 2));
        int endSec = Math.min(sections.length - 1, chunk.getSectionIndexFromSectionY(y1 >> 2));
        boolean changed = false;
        for (int secIdx = startSec; secIdx <= endSec; secIdx++) {
            LevelChunkSection section = sections[secIdx];
            if (section == null) continue;
            PalettedContainerRO<Holder<Biome>> prev = section.getBiomes();
            if (prev.bitsPerEntry() == 0 && holder.equals(prev.get(0, 0, 0))) continue;
            int secQy0 = chunk.getSectionYFromSectionIndex(secIdx) << 2;
            if (fullXZ && y0 <= secQy0 && y1 >= secQy0 + 3) {
                section.fillBiomesFromNoise((lx, ly, lz) -> holder, 0, 0, 0);
            } else {
                writePartialSection(section, prev, holder, chunkQx0, secQy0, chunkQz0, x0, x1, y0, y1, z0, z1);
            }
            changed = true;
        }
        return changed;
    }

    private static void writePartialSection(
            LevelChunkSection section, PalettedContainerRO<Holder<Biome>> prev, Holder<Biome> holder,
            int chunkQx0, int secQy0, int chunkQz0,
            int x0, int x1, int y0, int y1, int z0, int z1
    ) {
        section.fillBiomesFromNoise((lx, ly, lz) -> {
            int qx = chunkQx0 + lx, qy = secQy0 + ly, qz = chunkQz0 + lz;
            return (qx >= x0 && qx <= x1 && qy >= y0 && qy <= y1 && qz >= z0 && qz <= z1)
                    ? holder : prev.get(lx, ly, lz);
        }, 0, 0, 0);
    }

    @SuppressWarnings("unchecked")
    static PalettedContainerRO<Holder<Biome>>[] captureBiomeContainers(LevelChunk chunk) {
        LevelChunkSection[] sections = chunk.getSections();
        PalettedContainerRO<Holder<Biome>>[] out = (PalettedContainerRO<Holder<Biome>>[]) new PalettedContainerRO<?>[sections.length];
        for (int i = 0; i < sections.length; i++) {
            if (sections[i] != null) out[i] = sections[i].getBiomes().copy();
        }
        return out;
    }

    static void restoreBiomeContainers(
            ServerLevel level, LevelChunk chunk, PalettedContainerRO<Holder<Biome>>[] saved,
            @Nullable NativePacketAccess packets
    ) {
        TickThread.ensureTickThread(level, chunk.getPos().x(), chunk.getPos().z(),
                "ChunkBiomeWriter#restoreBiomeContainers must run on owning region tick thread");
        LevelChunkSection[] sections = chunk.getSections();
        int limit = Math.min(sections.length, saved.length);
        for (int i = 0; i < limit; i++) {
            PalettedContainerRO<Holder<Biome>> container = saved[i];
            LevelChunkSection section = sections[i];
            if (section == null || container == null) continue;
            section.fillBiomesFromNoise((lx, ly, lz) -> container.get(lx, ly, lz), 0, 0, 0);
        }
        chunk.markUnsaved();
        if (packets != null) ChunkSectionWriter.broadcastBiomes(level, chunk, packets);
    }

    private static final class BiomeCursor {
        org.bukkit.block.@Nullable Biome lastBiome;
        @Nullable Holder<Biome> lastHolder;
        Holder<Biome> @Nullable [] secHolders;

        Holder<Biome> resolve(org.bukkit.block.Biome biome) {
            if (biome != lastBiome) {
                lastBiome = biome;
                lastHolder = CraftBiome.bukkitToMinecraftHolder(biome);
            }
            return lastHolder;
        }
    }

    static void restoreBiomes(
            ServerLevel level, LevelChunk chunk, org.bukkit.block.Biome[] cells, @Nullable NativePacketAccess packets
    ) {
        TickThread.ensureTickThread(level, chunk.getPos().x(), chunk.getPos().z(),
                "ChunkBiomeWriter#restoreBiomes must run on owning region tick thread");
        LevelChunkSection[] sections = chunk.getSections();
        int minQy = level.getMinY() >> 2;
        BiomeCursor cursor = new BiomeCursor();
        for (int secIdx = 0; secIdx < sections.length; secIdx++) {
            LevelChunkSection section = sections[secIdx];
            if (section == null) continue;
            int base = ((chunk.getSectionYFromSectionIndex(secIdx) << 2) - minQy) << 4;
            if (base >= 0 && base + 64 <= cells.length) restoreSection(section, cells, base, cursor);
        }
        chunk.markUnsaved();
        if (packets != null) ChunkSectionWriter.broadcastBiomes(level, chunk, packets);
    }

    @SuppressWarnings("unchecked")
    private static void restoreSection(
            LevelChunkSection section, org.bukkit.block.Biome[] cells, int base, BiomeCursor cursor
    ) {
        org.bukkit.block.Biome first = cells[base];
        if (isUniformSlice(cells, base, first)) {
            fillUniformSection(section, cursor.resolve(first));
            return;
        }
        Holder<Biome>[] local = cursor.secHolders;
        if (local == null) {
            local = (Holder<Biome>[]) new Holder<?>[64];
            cursor.secHolders = local;
        }
        for (int j = 0; j < 64; j++) local[j] = cursor.resolve(cells[base + j]);
        Holder<Biome>[] holders = local;
        section.fillBiomesFromNoise((lx, ly, lz) -> holders[(ly << 4) | (lz << 2) | lx], 0, 0, 0);
    }

    private static void fillUniformSection(LevelChunkSection section, Holder<Biome> uniform) {
        PalettedContainerRO<Holder<Biome>> cur = section.getBiomes();
        if (cur.bitsPerEntry() != 0 || !uniform.equals(cur.get(0, 0, 0))) {
            section.fillBiomesFromNoise((lx, ly, lz) -> uniform, 0, 0, 0);
        }
    }

    private static boolean isUniformSlice(org.bukkit.block.Biome[] cells, int base, org.bukkit.block.Biome first) {
        for (int j = 1; j < 64; j++) {
            if (cells[base + j] != first) return false;
        }
        return true;
    }
}
