package com.aether.engine.world;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.io.ChunkSystemRegionFileStorage;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionFileType;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.AetherScheduler;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.RegionFile;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/**
 * Direct Moonrise {@link ChunkSystemRegionFileStorage} / {@link MoonriseRegionFileIO} probe,
 * stateless offline MC 26.3 chunk/entity NBT occupancy inspector, and orphan entity deleter.
 */
@ThreadSafe
final class RegionStorageProbe {

    static final byte FLAG_CHUNK = 1;
    static final byte FLAG_ENTITY = 2;

    private RegionStorageProbe() {}

    /** Blocking flush of Moonrise write queues; invoke from an async disk IO lane. */
    static void flushStorages(ServerLevel level, boolean includeEntities) {
        MoonriseRegionFileIO.flush(level, RegionFileType.CHUNK_DATA);
        if (includeEntities) {
            MoonriseRegionFileIO.flush(level, RegionFileType.ENTITY_DATA);
        }
    }

    /** Probes region-file headers for a single 32x32 region without loading chunks; invoke from an async disk IO lane. */
    static byte[] probeRegion(ServerLevel level, LongArrayList regionChunks, boolean includeEntities) {
        byte[] flags = new byte[regionChunks.size()];
        ChunkSystemServerLevel sys = (ChunkSystemServerLevel) level;
        probeStorage(sys.moonrise$getChunkDataController().getCache(), regionChunks, flags, FLAG_CHUNK);
        if (includeEntities) {
            probeStorage(sys.moonrise$getEntityChunkDataController().getCache(), regionChunks, flags, FLAG_ENTITY);
        }
        return flags;
    }

    private static void probeStorage(
            ChunkSystemRegionFileStorage storage, LongArrayList regionChunks, byte[] flags, byte bit
    ) {
        long first = regionChunks.getLong(0);
        int fx = PackedPos.chunkX(first), fz = PackedPos.chunkZ(first);
        if (storage.moonrise$doesRegionFileNotExistNoIO(fx, fz)) return;
        RegionFile rf = storage.moonrise$getRegionFileIfLoaded(fx, fz);
        if (rf == null) {
            try {
                rf = storage.moonrise$getRegionFileIfExists(fx, fz);
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed probing region (" + (fx >> 5) + "," + (fz >> 5) + ")", ex);
            }
        }
        if (rf == null) return;
        for (int i = 0, n = regionChunks.size(); i < n; i++) {
            long key = regionChunks.getLong(i);
            if (rf.hasChunk(new ChunkPos(PackedPos.chunkX(key), PackedPos.chunkZ(key)))) {
                flags[i] |= bit;
            }
        }
    }

    static CompletableFuture<@Nullable CompoundTag> loadDataAsync(
            ServerLevel level, int cx, int cz, RegionFileType type
    ) {
        CompletableFuture<@Nullable CompoundTag> future = new CompletableFuture<>();
        MoonriseRegionFileIO.loadDataAsync(level, cx, cz, type, (tag, error) -> {
            if (error != null) future.completeExceptionally(error);
            else future.complete(tag);
        }, false, Priority.LOW);
        return future;
    }

    static CompletableFuture<Integer> purgeOrphanEntityChunks(
            World world, ServerLevel level, long[] keys,
            AetherScheduler scheduler, AsyncChunkLease leases,
            BiConsumer<ServerLevel, LevelChunk> loadedCleaner
    ) {
        if (keys.length == 0) return CompletableFuture.completedFuture(0);
        long[] unique = new LongOpenHashSet(keys).toLongArray();
        AsyncChunkLease.Reservation lease = leases.reserve(world.getUID(), unique);
        CompletableFuture<Integer> work = lease.ready().thenCompose(ignored -> {
            List<CompletableFuture<Void>> loadedTasks = new ArrayList<>();
            for (long key : unique) {
                int cx = PackedPos.chunkX(key), cz = PackedPos.chunkZ(key);
                if (((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz) != null) {
                    loadedTasks.add(scheduler.supplyAtChunk(world, cx, cz, () -> {
                        LevelChunk loaded = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(cx, cz);
                        if (loaded != null) loadedCleaner.accept(level, loaded);
                        else MoonriseRegionFileIO.scheduleSave(level, cx, cz, null, RegionFileType.ENTITY_DATA);
                        return (Void) null;
                    }));
                } else {
                    MoonriseRegionFileIO.scheduleSave(level, cx, cz, null, RegionFileType.ENTITY_DATA);
                }
            }
            if (loadedTasks.isEmpty()) return CompletableFuture.completedFuture(unique.length);
            return CompletableFuture.allOf(loadedTasks.toArray(CompletableFuture[]::new)).thenApply(v -> unique.length);
        });
        work.whenComplete((ignoredRes, ignoredErr) -> lease.release().run());
        return work.copy();
    }

    static boolean isChunkOccupied(
            @Nullable CompoundTag tag, @Nullable String defaultBiomeId,
            boolean includeEmbeddedEntities, @Nullable Predicate<String> entityIdFilter
    ) {
        if (tag == null) return false;
        if (!tag.getListOrEmpty("block_entities").isEmpty()) return true;
        if (includeEmbeddedEntities && hasMatchingEntities(tag.getListOrEmpty("entities"), entityIdFilter)) return true;
        ListTag sections = tag.getListOrEmpty("sections");
        for (int i = 0, n = sections.size(); i < n; i++) {
            CompoundTag sec = sections.getCompoundOrEmpty(i);
            if (hasOccupiedBlocks(sec)) return true;
            if (defaultBiomeId != null && hasNonDefaultBiome(sec, defaultBiomeId)) return true;
        }
        return false;
    }

    static boolean isEntityChunkOccupied(@Nullable CompoundTag tag, @Nullable Predicate<String> entityIdFilter) {
        return tag != null && hasMatchingEntities(tag.getListOrEmpty("Entities"), entityIdFilter);
    }

    static String normalizeMinecraftId(String raw) {
        if (raw.isEmpty() || raw.indexOf(':') >= 0) return raw;
        return "minecraft:" + raw;
    }

    private static boolean hasMatchingEntities(ListTag entities, @Nullable Predicate<String> entityIdFilter) {
        if (entities.isEmpty()) return false;
        if (entityIdFilter == null) return true;
        for (int i = 0, n = entities.size(); i < n; i++) {
            if (entityIdFilter.test(entities.getCompoundOrEmpty(i).getStringOr("id", ""))) return true;
        }
        return false;
    }

    private static boolean hasOccupiedBlocks(CompoundTag section) {
        Optional<CompoundTag> opt = section.getCompound("block_states");
        if (opt.isEmpty()) return false;
        CompoundTag states = opt.get();
        ListTag palette = states.getListOrEmpty("palette");
        int size = palette.size();
        if (size == 0) return false;
        if (size == 1) return !isAirPaletteEntry(palette.get(0));
        if (!isAirPaletteEntry(palette.get(0))) return true;
        return !hasAllZeroData(states);
    }

    private static boolean hasNonDefaultBiome(CompoundTag section, String defaultBiomeId) {
        Optional<CompoundTag> opt = section.getCompound("biomes");
        if (opt.isEmpty()) return false;
        CompoundTag biomes = opt.get();
        ListTag palette = biomes.getListOrEmpty("palette");
        int size = palette.size();
        if (size == 0) return false;
        if (size == 1) return !matchesBiome(palette.get(0), defaultBiomeId);
        if (!matchesBiome(palette.get(0), defaultBiomeId)) return true;
        return !hasAllZeroData(biomes);
    }

    private static boolean hasAllZeroData(CompoundTag container) {
        Optional<long[]> opt = container.getLongArray("data");
        if (opt.isEmpty()) return false;
        long[] data = opt.get();
        for (int i = 0; i < data.length; i++) {
            if (data[i] != 0L) return false;
        }
        return true;
    }

    private static boolean isAirPaletteEntry(Tag entry) {
        if (entry instanceof StringTag st) return isAirName(st.value());
        if (entry instanceof CompoundTag ct) {
            String id = ct.getStringOr("id", "");
            if (id.isEmpty()) id = ct.getStringOr("Name", "");
            return isAirName(id);
        }
        return false;
    }

    private static boolean isAirName(String raw) {
        String normalized = normalizeMinecraftId(raw);
        return "minecraft:air".equals(normalized)
                || "minecraft:cave_air".equals(normalized)
                || "minecraft:void_air".equals(normalized);
    }

    private static boolean matchesBiome(Tag entry, String defaultBiomeId) {
        return entry instanceof StringTag st && normalizeMinecraftId(st.value()).equals(defaultBiomeId);
    }
}
