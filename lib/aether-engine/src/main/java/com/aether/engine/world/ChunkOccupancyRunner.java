package com.aether.engine.world;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO.RegionFileType;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.world.ChunkOccupancyScanner.EntityMode;
import com.aether.engine.world.ChunkOccupancyScanner.ScanRequest;
import com.aether.engine.world.ChunkOccupancyScanner.ScanResult;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.block.CraftBiome;
import org.bukkit.craftbukkit.entity.CraftEntityType;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/** Package-private NMS execution pipeline backing {@link ChunkOccupancyScanner}. */
@ThreadSafe
final class ChunkOccupancyRunner {

    private record DiskCandidates(LongArrayList keys, ByteArrayList flags) {}

    private static final class ScanState {
        final AetherScheduler scheduler;
        final BackgroundIoExecutor disk;
        final World world;
        final ServerLevel level;
        final ScanRequest req;
        final @Nullable Holder<Biome> defaultBiomeHolder;
        final @Nullable String defaultBiomeId;
        final @Nullable Predicate<EntityType> entityFilter;
        final @Nullable Registry<EntityType> entityRegistry;
        final @Nullable ConcurrentHashMap<net.minecraft.world.entity.EntityType<?>, Boolean> loadedTypeCache;
        final @Nullable ConcurrentHashMap<String, Boolean> diskTypeCache;
        final @Nullable Predicate<String> diskEntityIdFilter;
        final LongOpenHashSet occupied = new LongOpenHashSet();
        final LongOpenHashSet orphanEntities = new LongOpenHashSet();
        final LongArrayList fellBackToDisk = new LongArrayList();
        final LongArrayList recheckLoaded = new LongArrayList();
        final AtomicInteger loadedInspected = new AtomicInteger();
        final AtomicInteger diskInspected = new AtomicInteger();
        final AtomicInteger prunedAbsent = new AtomicInteger();

        ScanState(AetherScheduler scheduler, BackgroundIoExecutor disk, World world, ServerLevel level,
                  ScanRequest req, @Nullable Holder<Biome> defaultBiomeHolder, @Nullable String defaultBiomeId) {
            this.scheduler = scheduler;
            this.disk = disk;
            this.world = world;
            this.level = level;
            this.req = req;
            this.defaultBiomeHolder = defaultBiomeHolder;
            this.defaultBiomeId = defaultBiomeId;
            this.entityFilter = req.entityMode() == EntityMode.NONE ? null : req.entityFilter();
            if (entityFilter != null) {
                entityRegistry = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENTITY_TYPE);
                loadedTypeCache = new ConcurrentHashMap<>(16);
                diskTypeCache = new ConcurrentHashMap<>(16);
                diskEntityIdFilter = this::matchesDiskEntityId;
            } else {
                entityRegistry = null;
                loadedTypeCache = null;
                diskTypeCache = null;
                diskEntityIdFilter = null;
            }
        }

        boolean matchesLoadedType(net.minecraft.world.entity.EntityType<?> nmsType) {
            if (entityFilter == null || loadedTypeCache == null) return true;
            return loadedTypeCache.computeIfAbsent(nmsType, t -> entityFilter.test(CraftEntityType.minecraftToBukkit(t)));
        }

        private boolean matchesDiskEntityId(String rawId) {
            if (entityFilter == null || diskTypeCache == null || entityRegistry == null) return true;
            if (rawId.isEmpty()) return true;
            return diskTypeCache.computeIfAbsent(rawId, id -> {
                NamespacedKey key = NamespacedKey.fromString(RegionStorageProbe.normalizeMinecraftId(id));
                EntityType bukkit = key != null ? entityRegistry.get(key) : null;
                return bukkit == null || entityFilter.test(bukkit);
            });
        }

        synchronized void addOccupied(long key) { occupied.add(key); }
        synchronized void addOrphanEntity(long key) { orphanEntities.add(key); }
        synchronized void addFallbackToDisk(long key) { fellBackToDisk.add(key); }
        synchronized void addRecheckLoaded(long key) { recheckLoaded.add(key); }

        synchronized LongArrayList drainFallbacks() {
            LongArrayList out = new LongArrayList(fellBackToDisk);
            fellBackToDisk.clear();
            return out;
        }

        synchronized LongArrayList drainRechecks() {
            LongArrayList out = new LongArrayList(recheckLoaded);
            recheckLoaded.clear();
            return out;
        }

        synchronized ScanResult toResult() {
            orphanEntities.removeAll(occupied);
            long[] chunks = occupied.toLongArray();
            long[] orphans = orphanEntities.toLongArray();
            Arrays.sort(chunks);
            Arrays.sort(orphans);
            return new ScanResult(chunks, orphans, loadedInspected.get(), diskInspected.get(), prunedAbsent.get());
        }
    }

    private ChunkOccupancyRunner() {}

    static CompletableFuture<ScanResult> scan(
            AetherScheduler scheduler, BackgroundIoExecutor disk, World world, ScanRequest request
    ) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        Holder<Biome> biomeHolder = request.defaultBiome() != null
                ? CraftBiome.bukkitToMinecraftHolder(request.defaultBiome()) : null;
        String biomeId = biomeHolder != null ? biomeHolder.getRegisteredName() : null;
        LongArrayList loaded = new LongArrayList();
        LongArrayList unloaded = new LongArrayList();
        partitionInitial(level, request, loaded, unloaded);
        ScanState state = new ScanState(scheduler, disk, world, level, request, biomeHolder, biomeId);
        return inspectLoadedWaves(state, loaded, 0, true)
                .thenCompose(v -> inspectUnloadedPhase(state, unloaded))
                .thenCompose(v -> {
                    LongArrayList recheck = state.drainRechecks();
                    return recheck.isEmpty()
                            ? CompletableFuture.completedFuture(null)
                            : inspectLoadedWaves(state, recheck, 0, false);
                })
                .thenApply(v -> state.toResult());
    }

    private static void partitionInitial(
            ServerLevel level, ScanRequest req, LongArrayList loaded, LongArrayList unloaded
    ) {
        ChunkSystemLevel sys = (ChunkSystemLevel) level;
        for (int cz = req.minChunkZ(); cz <= req.maxChunkZ(); cz++) {
            for (int cx = req.minChunkX(); cx <= req.maxChunkX(); cx++) {
                long key = PackedPos.packChunk(cx, cz);
                if (sys.moonrise$getFullChunkIfLoaded(cx, cz) != null) loaded.add(key);
                else unloaded.add(key);
            }
        }
    }

    private static CompletableFuture<Void> inspectLoadedWaves(
            ScanState state, LongArrayList keys, int offset, boolean allowDiskFallback
    ) {
        int size = keys.size();
        if (offset >= size) return CompletableFuture.completedFuture(null);
        int end = Math.min(size, offset + state.req.chunksPerWave());
        CompletableFuture<Void> wave = WorldEditEngine.submitWave(offset, end, i -> {
            long key = keys.getLong(i);
            int cx = PackedPos.chunkX(key), cz = PackedPos.chunkZ(key);
            return state.scheduler.supplyAtChunk(state.world, cx, cz, () -> {
                inspectLoadedOnRegion(state, key, cx, cz, allowDiskFallback);
                return (Void) null;
            });
        });
        return end == size ? wave : wave.thenCompose(v -> inspectLoadedWaves(state, keys, end, allowDiskFallback));
    }

    private static void inspectLoadedOnRegion(
            ScanState state, long key, int cx, int cz, boolean allowDiskFallback
    ) {
        TickThread.ensureTickThread(state.level, cx, cz, "ChunkOccupancyScanner must run on owning region tick thread");
        ChunkSystemLevel sys = (ChunkSystemLevel) state.level;
        LevelChunk chunk = sys.moonrise$getFullChunkIfLoaded(cx, cz);
        if (chunk == null) {
            if (allowDiskFallback) state.addFallbackToDisk(key);
            return;
        }
        state.loadedInspected.incrementAndGet();
        if (hasLoadedTerrainOrBiome(chunk, state.defaultBiomeHolder)) {
            state.addOccupied(key);
            return;
        }
        if (state.req.entityMode() == EntityMode.NONE) return;
        ChunkEntitySlices slices = sys.moonrise$getEntityLookup().getChunk(cx, cz);
        if (slices != null && matchesLoadedEntity(state, slices)) {
            state.addOccupied(key);
            return;
        }
        if (allowDiskFallback && (slices == null || slices.isTransient())) {
            state.addFallbackToDisk(key);
        }
    }

    private static boolean hasLoadedTerrainOrBiome(LevelChunk chunk, @Nullable Holder<Biome> defaultBiome) {
        if (!chunk.getBlockEntities().isEmpty()) return true;
        for (LevelChunkSection section : chunk.getSections()) {
            if (!section.hasOnlyAir()) return true;
            if (defaultBiome != null && !ChunkSectionWriter.isUniformBiome(section.getBiomes(), defaultBiome)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesLoadedEntity(ScanState state, ChunkEntitySlices slices) {
        if (slices.isEmpty()) return false;
        boolean requirePersistent = state.req.entityMode() == EntityMode.PERSISTENT;
        for (Entity entity : slices.getAllEntities()) {
            if (entity instanceof ServerPlayer) continue;
            if (requirePersistent && !entity.persist) continue;
            if (state.matchesLoadedType(entity.getType())) return true;
        }
        return false;
    }

    private static CompletableFuture<Void> inspectUnloadedPhase(ScanState state, LongArrayList unloaded) {
        LongArrayList fallbacks = state.drainFallbacks();
        if (!fallbacks.isEmpty()) unloaded.addAll(fallbacks);
        if (unloaded.isEmpty()) return CompletableFuture.completedFuture(null);
        return state.disk.supply(() -> probeDiskRegions(state, unloaded))
                .thenCompose(candidates -> inspectDiskWaves(state, candidates, 0));
    }

    private static DiskCandidates probeDiskRegions(ScanState state, LongArrayList candidates) {
        boolean includeEntities = state.req.entityMode() != EntityMode.NONE;
        RegionStorageProbe.flushStorages(state.level, includeEntities);
        Long2ObjectOpenHashMap<LongArrayList> byRegion = new Long2ObjectOpenHashMap<>(4);
        for (int i = 0, n = candidates.size(); i < n; i++) {
            long key = candidates.getLong(i);
            long regionKey = PackedPos.packChunk(PackedPos.chunkX(key) >> 5, PackedPos.chunkZ(key) >> 5);
            LongArrayList group = byRegion.get(regionKey);
            if (group == null) {
                group = new LongArrayList();
                byRegion.put(regionKey, group);
            }
            group.add(key);
        }
        LongArrayList presentKeys = new LongArrayList();
        ByteArrayList presentFlags = new ByteArrayList();
        ChunkSystemLevel sys = (ChunkSystemLevel) state.level;
        for (var it = byRegion.values().iterator(); it.hasNext(); ) {
            LongArrayList group = it.next();
            byte[] flags = RegionStorageProbe.probeRegion(state.level, group, includeEntities);
            for (int i = 0, n = group.size(); i < n; i++) {
                long key = group.getLong(i);
                byte flag = flags[i];
                if (flag != 0) {
                    presentKeys.add(key);
                    presentFlags.add(flag);
                } else if (sys.moonrise$getFullChunkIfLoaded(PackedPos.chunkX(key), PackedPos.chunkZ(key)) != null) {
                    state.addRecheckLoaded(key);
                } else {
                    state.prunedAbsent.incrementAndGet();
                }
            }
        }
        return new DiskCandidates(presentKeys, presentFlags);
    }

    private static CompletableFuture<Void> inspectDiskWaves(ScanState state, DiskCandidates candidates, int offset) {
        int size = candidates.keys.size();
        if (offset >= size) return CompletableFuture.completedFuture(null);
        int end = Math.min(size, offset + state.req.chunksPerWave());
        CompletableFuture<Void> wave = WorldEditEngine.submitWave(offset, end, i ->
                inspectDiskChunk(state, candidates.keys.getLong(i), candidates.flags.getByte(i)));
        return end == size ? wave : wave.thenCompose(v -> inspectDiskWaves(state, candidates, end));
    }

    private static CompletableFuture<Void> inspectDiskChunk(ScanState state, long key, byte flag) {
        int cx = PackedPos.chunkX(key), cz = PackedPos.chunkZ(key);
        boolean hasChunk = (flag & RegionStorageProbe.FLAG_CHUNK) != 0;
        boolean hasEntity = (flag & RegionStorageProbe.FLAG_ENTITY) != 0;
        boolean includeEntities = state.req.entityMode() != EntityMode.NONE;
        state.diskInspected.incrementAndGet();
        if (hasChunk) {
            return RegionStorageProbe.loadDataAsync(state.level, cx, cz, RegionFileType.CHUNK_DATA)
                    .thenCompose(tag -> {
                        if (RegionStorageProbe.isChunkOccupied(tag, state.defaultBiomeId, includeEntities, state.diskEntityIdFilter)) {
                            state.addOccupied(key);
                            return CompletableFuture.completedFuture(null);
                        }
                        if (includeEntities && hasEntity) {
                            return inspectEntityDiskTag(state, key, cx, cz, tag != null);
                        }
                        checkConcurrentLoad(state, key, cx, cz);
                        return CompletableFuture.completedFuture(null);
                    });
        }
        if (includeEntities && hasEntity) {
            return inspectEntityDiskTag(state, key, cx, cz, false);
        }
        return CompletableFuture.completedFuture(null);
    }

    private static CompletableFuture<Void> inspectEntityDiskTag(
            ScanState state, long key, int cx, int cz, boolean hasChunkData
    ) {
        return RegionStorageProbe.loadDataAsync(state.level, cx, cz, RegionFileType.ENTITY_DATA)
                .thenAccept(tag -> {
                    if (RegionStorageProbe.isEntityChunkOccupied(tag, state.diskEntityIdFilter)) {
                        if (hasChunkData) state.addOccupied(key);
                        else if (((ChunkSystemLevel) state.level).moonrise$getFullChunkIfLoaded(cx, cz) != null) {
                            state.addRecheckLoaded(key);
                        } else {
                            state.addOrphanEntity(key);
                        }
                    } else {
                        checkConcurrentLoad(state, key, cx, cz);
                    }
                });
    }

    private static void checkConcurrentLoad(ScanState state, long key, int cx, int cz) {
        if (((ChunkSystemLevel) state.level).moonrise$getFullChunkIfLoaded(cx, cz) != null) {
            state.addRecheckLoaded(key);
        }
    }
}
