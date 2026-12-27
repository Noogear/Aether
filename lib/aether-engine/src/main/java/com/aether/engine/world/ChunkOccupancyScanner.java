package com.aether.engine.world;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.exec.BackgroundIoExecutor.IoDomain;
import com.aether.engine.runtime.AetherScheduler;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * Physical chunk occupancy scanner combining live region-thread inspection, Moonrise region-file
 * presence probing, and non-loading offline NBT inspection against a void baseline.
 */
@ThreadSafe
public final class ChunkOccupancyScanner {

    private static final int MAX_SCAN_CHUNKS = 1_048_576;

    /** Engine-level entity persistence filter used while determining whether a chunk is occupied. */
    public enum EntityMode {
        /** Inspect blocks, block entities, and biomes only. */
        NONE,
        /** Match any non-player entity in the chunk. */
        NON_PLAYER,
        /** Match persistent non-player entities ({@code Entity#persist} when loaded; all serialized disk entities). */
        PERSISTENT
    }

    /** Validated chunk rectangle and void-baseline options for {@link #scan(World, ScanRequest)}. */
    public record ScanRequest(
            int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ,
            @Nullable Biome defaultBiome,
            EntityMode entityMode,
            @Nullable Predicate<EntityType> entityFilter,
            int chunksPerWave
    ) {
        public ScanRequest(
                int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ,
                @Nullable Biome defaultBiome, EntityMode entityMode, int chunksPerWave
        ) {
            this(minChunkX, minChunkZ, maxChunkX, maxChunkZ, defaultBiome, entityMode, null, chunksPerWave);
        }

        public ScanRequest {
            if (minChunkX > maxChunkX || minChunkZ > maxChunkZ) {
                throw new IllegalArgumentException("Invalid chunk bounds");
            }
            long width = (long) maxChunkX - minChunkX + 1L;
            long depth = (long) maxChunkZ - minChunkZ + 1L;
            if (width > MAX_SCAN_CHUNKS / depth) {
                throw new IllegalArgumentException("Scan exceeds " + MAX_SCAN_CHUNKS + " chunks");
            }
            Objects.requireNonNull(entityMode, "entityMode");
            if (chunksPerWave < 1) {
                throw new IllegalArgumentException("chunksPerWave must be positive: " + chunksPerWave);
            }
        }
    }

    /** Sorted physical occupancy scan result separated into normal chunks and orphan entity-only chunks. */
    public record ScanResult(
            long[] chunkKeys, long[] orphanEntityChunkKeys,
            int loadedInspected, int diskInspected, int prunedAbsent
    ) {
        public ScanResult {
            chunkKeys = chunkKeys.clone();
            orphanEntityChunkKeys = orphanEntityChunkKeys.clone();
        }

        @Override public long[] chunkKeys() { return chunkKeys.clone(); }
        @Override public long[] orphanEntityChunkKeys() { return orphanEntityChunkKeys.clone(); }

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof ScanResult o
                    && loadedInspected == o.loadedInspected
                    && diskInspected == o.diskInspected
                    && prunedAbsent == o.prunedAbsent
                    && Arrays.equals(chunkKeys, o.chunkKeys)
                    && Arrays.equals(orphanEntityChunkKeys, o.orphanEntityChunkKeys);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(loadedInspected, diskInspected, prunedAbsent);
            result = 31 * result + Arrays.hashCode(chunkKeys);
            return 31 * result + Arrays.hashCode(orphanEntityChunkKeys);
        }

        @Override
        public String toString() {
            return "ScanResult[chunks=" + chunkKeys.length + ", orphanEntities=" + orphanEntityChunkKeys.length
                    + ", loadedInspected=" + loadedInspected + ", diskInspected=" + diskInspected
                    + ", prunedAbsent=" + prunedAbsent + "]";
        }
    }

    private final AetherScheduler scheduler;
    private final BackgroundIoExecutor disk;

    public ChunkOccupancyScanner(AetherScheduler scheduler, BackgroundIoExecutor io) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.disk = Objects.requireNonNull(io, "io").lane(IoDomain.DISK);
    }

    /** Scans the requested chunk rectangle and returns all physically occupied chunks. */
    public CompletableFuture<ScanResult> scan(World world, ScanRequest request) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(request, "request");
        return ChunkOccupancyRunner.scan(scheduler, disk, world, request);
    }
}
