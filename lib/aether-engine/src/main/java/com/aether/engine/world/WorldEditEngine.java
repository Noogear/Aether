package com.aether.engine.world;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.craftbukkit.CraftChunk;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Folia-native, non-blocking, wave-throttled asynchronous world edit, template paste, and island reset engine.
 * Combines deadlock-free {@link AsyncChunkLease} overlap serialization, {@code chunksPerWave} throttling,
 * {@link AetherScheduler#runAtChunk}, direct {@link ChunkSectionWriter}, Moonrise
 * {@link StarLightLightingProvider#starlight$serverRelightChunks}, and {@link PacketTransport} pooled fan-out.
 */
@ThreadSafe
public final class WorldEditEngine implements AutoCloseable {

    /** Options controlling air skipping, StarLight relighting, viewer updates, and wave throttling. */
    public record PasteOptions(boolean skipAir, boolean relight, boolean notifyViewers, int chunksPerWave) {
        public static final PasteOptions FAST = new PasteOptions(true, false, true, 16);
        public static final PasteOptions ISLAND_PASTE = new PasteOptions(true, true, true, 8);
        public static final PasteOptions ISLAND_CLEAR = new PasteOptions(false, true, true, 16);

        public PasteOptions {
            if (chunksPerWave <= 0) throw new IllegalArgumentException("chunksPerWave must be positive: " + chunksPerWave);
        }
    }

    /** Summary statistics returned upon completing a batch or template world edit. */
    public record EditResult(int chunksTouched, int blocksWritten, int relitChunks, long elapsedNanos,
                             long[] affectedChunkKeys) {
        public EditResult {
            affectedChunkKeys = affectedChunkKeys.clone();
        }

        @Override public long[] affectedChunkKeys() { return affectedChunkKeys.clone(); }
    }

    /** Optional entity removal and replacement biome for cleared chunks. */
    public record ClearOptions(boolean clearEntities, @Nullable Biome resetBiome) {}

    /** Biome writes can skip unloaded, ungenerated chunks and suppress viewer updates. */
    public record BiomeFillOptions(boolean generateMissing, boolean notifyViewers, int chunksPerWave) {
        public static final BiomeFillOptions DEFAULT = new BiomeFillOptions(true, true, 8);

        public BiomeFillOptions {
            if (chunksPerWave < 1) throw new IllegalArgumentException("chunksPerWave");
        }
    }

    private record ChunkWork(int chunkX, int chunkZ, Consumer<LevelChunk> mutation) {}

    private final AetherScheduler scheduler;
    private final NativePacketAccess packets;
    private final AsyncChunkLease leases = new AsyncChunkLease();
    private final LifecycleListener lifecycleListener = new LifecycleListener();

    public WorldEditEngine(AetherScheduler scheduler, PacketTransport transport) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.packets = EngineInternals.packetsOf(Objects.requireNonNull(transport, "transport"));
    }

    public CompletableFuture<EditResult> pasteTemplate(
            World world, int anchorX, int anchorY, int anchorZ,
            StructureRotation rotation, ChunkTemplate template, PasteOptions options
    ) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(rotation, "rotation");
        Objects.requireNonNull(options, "options");
        BlockEditBatch batch = template.toEditBatch(anchorX, anchorY, anchorZ, rotation, options.skipAir());
        return applyBatch(world, batch, options);
    }

    public CompletableFuture<EditResult> applyBatch(World world, BlockEditBatch batch, PasteOptions options) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(options, "options");
        long startNanos = System.nanoTime();
        if (batch.isEmpty()) {
            return CompletableFuture.completedFuture(new EditResult(0, 0, 0, System.nanoTime() - startNanos, new long[0]));
        }
        ServerLevel level = ((CraftWorld) world).getHandle();
        boolean immediateDelta = options.notifyViewers() && !options.relight();
        AtomicInteger writtenTotal = new AtomicInteger();
        List<ChunkWork> jobs = new ArrayList<>(batch.chunkCount());
        for (BlockEditBatch.ChunkEdits edits : batch.rawChunks().values()) {
            jobs.add(new ChunkWork(edits.chunkX, edits.chunkZ, chunk ->
                    writtenTotal.addAndGet(ChunkSectionWriter.applyChunkEdits(level, chunk, edits, immediateDelta, packets))
            ));
        }
        return runLeasedPipeline(world, level, jobs, writtenTotal, options, true, startNanos, null);
    }

    public CompletableFuture<EditResult> clearChunks(
            World world, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ, PasteOptions options
    ) {
        return clear(world, rectangle(minChunkX, minChunkZ, maxChunkX, maxChunkZ), new ClearOptions(false, null), options);
    }

    public CompletableFuture<EditResult> clearChunks(World world, int x0, int z0, int x1, int z1, ClearOptions options) {
        return clearChunkSet(world, rectangle(x0, z0, x1, z1), options);
    }

    public CompletableFuture<EditResult> clearChunkSet(World world, long[] keys, ClearOptions options) {
        return clear(world, keys, options, PasteOptions.ISLAND_CLEAR);
    }

    private CompletableFuture<EditResult> clear(World world, long[] keys, ClearOptions clear, PasteOptions options) {
        long startNanos = System.nanoTime();
        ServerLevel level = ((CraftWorld) world).getHandle();
        AtomicInteger clearedTotal = new AtomicInteger();
        List<ChunkWork> jobs = jobs(keys, chunk -> {
            if (clear.clearEntities()) {
                for (var entity : world.getChunkAt(chunk.getPos().x(), chunk.getPos().z()).getEntities()) {
                    if (!(entity instanceof Player)) entity.remove();
                }
            }
            clearedTotal.addAndGet(ChunkSectionWriter.clearLoadedChunk(level, chunk));
            if (clear.resetBiome() != null) ChunkSectionWriter.fillBiomes(level, chunk, clear.resetBiome(), null, null);
            if (options.notifyViewers() && !options.relight()) ChunkSectionWriter.broadcastFullChunk(level, chunk, packets);
        });
        return runLeasedPipeline(world, level, jobs, clearedTotal, options, false, startNanos, null);
    }

    public CompletableFuture<EditResult> fillBiomes(World world, RegionBox box, Biome biome, BiomeFillOptions options) {
        if (box.maxY() < world.getMinHeight() || box.minY() >= world.getMaxHeight()) {
            throw new IllegalArgumentException("Biome selection outside world");
        }
        long[] keys = rectangle(box.minX() >> 4, box.minZ() >> 4, box.maxX() >> 4, box.maxZ() >> 4);
        return fill(world, keys, box, biome, options);
    }

    public CompletableFuture<EditResult> fillBiomes(World world, long[] keys, Biome biome, BiomeFillOptions options) {
        return fill(world, keys, null, biome, options);
    }

    /** Restores a full chunk column of quart cells, ordered Y, Z, then X. */
    public CompletableFuture<EditResult> restoreBiomes(World world, long key, Biome[] cells) {
        if (cells.length != (world.getMaxHeight() - world.getMinHeight()) * 4) throw new IllegalArgumentException("Invalid column");
        Biome[] data = cells.clone();
        var level = ((CraftWorld) world).getHandle();
        var work = jobs(new long[]{key}, chunk -> ChunkSectionWriter.restoreBiomes(level, chunk, data, packets));
        return runLeasedPipeline(world, level, work, new AtomicInteger(), PasteOptions.FAST, true, System.nanoTime(), null);
    }

    private CompletableFuture<EditResult> fill(World world, long[] keys, @Nullable RegionBox box, Biome biome,
                                               BiomeFillOptions options) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        var undo = new ConcurrentLinkedQueue<ChunkWork>();
        var transport = options.notifyViewers() ? packets : null;
        var work = jobs(keys, chunk -> {
            int cx = chunk.getPos().x(), cz = chunk.getPos().z();
            var before = ChunkRegionScanner.captureBiomes(world, cx, cz);
            undo.add(new ChunkWork(cx, cz, target -> ChunkSectionWriter.restoreBiomes(level, target, before, transport)));
            ChunkSectionWriter.fillBiomes(level, chunk, biome, box, transport);
        });
        var waves = new PasteOptions(false, false, false, options.chunksPerWave());
        return runLeasedPipeline(world, level, work, new AtomicInteger(), waves, options.generateMissing(), System.nanoTime(), undo);
    }

    private static List<ChunkWork> jobs(long[] keys, Consumer<LevelChunk> mutation) {
        List<ChunkWork> jobs = new ArrayList<>(keys.length);
        new LongOpenHashSet(keys).forEach((long key) ->
                jobs.add(new ChunkWork(PackedPos.chunkX(key), PackedPos.chunkZ(key), mutation)));
        return jobs;
    }

    static long[] rectangle(int x0, int z0, int x1, int z1) {
        long width = Math.abs((long) x1 - x0) + 1, depth = Math.abs((long) z1 - z0) + 1;
        if (width > 1_048_576 / depth) throw new IllegalArgumentException("Edit exceeds 1048576 chunks");
        long[] keys = new long[(int) (width * depth)];
        for (int i = 0; i < keys.length; i++) {
            keys[i] = PackedPos.packChunk(Math.min(x0, x1) + i % (int) width, Math.min(z0, z1) + i / (int) width);
        }
        return keys;
    }

    /** Registers Bukkit world-unload cleanup hooks for chunk leases; close handle to unregister. */
    public Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        owner.getServer().getPluginManager().registerEvents(lifecycleListener, owner);
        return () -> HandlerList.unregisterAll(lifecycleListener);
    }

    @Override
    public void close() {
        HandlerList.unregisterAll(lifecycleListener);
    }

    private final class LifecycleListener implements Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onWorldUnload(WorldUnloadEvent event) { leases.removeWorld(event.getWorld().getUID()); }
    }

    AsyncChunkLease leases() { return leases; }

    private CompletableFuture<EditResult> runLeasedPipeline(
            World world, ServerLevel level, List<ChunkWork> jobs,
            AtomicInteger blocksTotal, PasteOptions options, boolean generateMissing, long startNanos,
            @Nullable ConcurrentLinkedQueue<ChunkWork> undo
    ) {
        long[] keys = new long[jobs.size()];
        for (int i = 0; i < jobs.size(); i++) {
            keys[i] = PackedPos.packChunk(jobs.get(i).chunkX(), jobs.get(i).chunkZ());
        }
        ConcurrentLinkedQueue<ChunkPos> touched = new ConcurrentLinkedQueue<>();
        AsyncChunkLease.Reservation lease = leases.reserve(world.getUID(), keys);
        CompletableFuture<EditResult> pipeline = lease.ready()
                .thenCompose(ignored -> executeWaves(world, jobs, 0, options.chunksPerWave(), generateMissing, touched))
                .thenCompose(ignored -> finishPipeline(world, level, new ArrayList<>(touched), blocksTotal, options, startNanos));
        if (undo != null) {
            pipeline = pipeline.exceptionallyCompose(error ->
                    executeWaves(world, new ArrayList<>(undo), 0, options.chunksPerWave(), true, new ConcurrentLinkedQueue<>())
                            .handle((ignored, failure) -> {
                                if (failure != null) error.addSuppressed(failure);
                                throw new java.util.concurrent.CompletionException(error);
                            }));
        }
        pipeline.whenComplete((ignoredRes, ignoredErr) -> lease.release().run());
        return pipeline.copy();
    }

    private CompletableFuture<Void> executeWaves(
            World world, List<ChunkWork> jobs, int offset, int waveSize,
            boolean generateMissing, ConcurrentLinkedQueue<ChunkPos> touched
    ) {
        if (offset >= jobs.size()) return CompletableFuture.completedFuture(null);
        int end = Math.min(offset + waveSize, jobs.size());
        List<CompletableFuture<Void>> waveFutures = new ArrayList<>(end - offset);
        for (int i = offset; i < end; i++) {
            waveFutures.add(scheduleChunkMutation(world, jobs.get(i), generateMissing, touched));
        }
        CompletableFuture<Void> waveDone = CompletableFuture.allOf(waveFutures.toArray(CompletableFuture[]::new));
        return end >= jobs.size() ? waveDone : waveDone.thenCompose(ignored -> executeWaves(world, jobs, end, waveSize, generateMissing, touched));
    }

    private CompletableFuture<Void> scheduleChunkMutation(
            World world, ChunkWork job, boolean generateMissing, ConcurrentLinkedQueue<ChunkPos> touched
    ) {
        return CompletableFuture.completedFuture(job)
                .thenCompose(j -> world.getChunkAtAsync(j.chunkX(), j.chunkZ(), generateMissing))
                .thenCompose(chunk -> {
                    if (chunk == null && !generateMissing) return CompletableFuture.completedFuture(null);
                    if (!(chunk instanceof CraftChunk craft)) throw new IllegalStateException("Missing edit chunk");
                    return scheduler.supplyAtChunk(world, job.chunkX(), job.chunkZ(), () -> {
                        if (!(craft.getHandle(ChunkStatus.FULL) instanceof LevelChunk nms)) {
                            throw new IllegalStateException("Incomplete edit chunk");
                        }
                        job.mutation().accept(nms);
                        touched.add(nms.getPos());
                        return (Void) null;
                    });
                });
    }

    private CompletableFuture<EditResult> finishPipeline(
            World world, ServerLevel level, List<ChunkPos> touched,
            AtomicInteger blocksTotal, PasteOptions options, long startNanos
    ) {
        long[] keys = new long[touched.size()];
        for (int i = 0; i < keys.length; i++) keys[i] = PackedPos.packChunk(touched.get(i).x(), touched.get(i).z());
        if (!options.relight() || touched.isEmpty()) {
            return CompletableFuture.completedFuture(
                    new EditResult(touched.size(), blocksTotal.get(), 0, System.nanoTime() - startNanos, keys)
            );
        }
        CompletableFuture<EditResult> result = new CompletableFuture<>();
        ConcurrentLinkedQueue<CompletableFuture<Void>> broadcasts = new ConcurrentLinkedQueue<>();
        StarLightLightingProvider light = level.getChunkSource().getLightEngine();
        light.starlight$serverRelightChunks(
                touched,
                relitPos -> {
                    if (options.notifyViewers()) broadcasts.add(scheduleBroadcast(world, level, relitPos));
                },
                totalRelit -> CompletableFuture.allOf(broadcasts.toArray(CompletableFuture[]::new))
                        .whenComplete((ignored, err) -> result.complete(
                                new EditResult(touched.size(), blocksTotal.get(), totalRelit, System.nanoTime() - startNanos, keys)
                        ))
        );
        return result;
    }

    private CompletableFuture<Void> scheduleBroadcast(World world, ServerLevel level, ChunkPos relitPos) {
        CompletableFuture<Void> sent = new CompletableFuture<>();
        scheduler.runAtChunk(world, relitPos.x(), relitPos.z(), () -> {
            try {
                LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(relitPos.x(), relitPos.z());
                if (chunk != null) ChunkSectionWriter.broadcastFullChunk(level, chunk, packets);
            } finally {
                sent.complete(null);
            }
        });
        return sent;
    }
}
