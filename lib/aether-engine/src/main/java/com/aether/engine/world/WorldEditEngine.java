package com.aether.engine.world;

import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.block.CraftBiome;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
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

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof EditResult o
                    && chunksTouched == o.chunksTouched
                    && blocksWritten == o.blocksWritten
                    && relitChunks == o.relitChunks
                    && elapsedNanos == o.elapsedNanos
                    && Arrays.equals(affectedChunkKeys, o.affectedChunkKeys);
        }

        @Override
        public int hashCode() {
            return 31 * Objects.hash(chunksTouched, blocksWritten, relitChunks, elapsedNanos)
                    + Arrays.hashCode(affectedChunkKeys);
        }

        @Override
        public String toString() {
            return "EditResult[chunksTouched=" + chunksTouched + ", blocksWritten=" + blocksWritten
                    + ", relitChunks=" + relitChunks + ", elapsedNanos=" + elapsedNanos
                    + ", affectedChunkKeys=" + Arrays.toString(affectedChunkKeys) + "]";
        }
    }

    /** Optional entity removal and replacement biome for cleared chunks. */
    public record ClearOptions(boolean clearEntities, @Nullable Biome resetBiome) {}

    /** Without generation, a region plan excludes missing chunks before committing to an exact selection. */
    public record BiomeFillOptions(boolean generateMissing, boolean notifyViewers, int chunksPerWave) {
        public static final BiomeFillOptions DEFAULT = new BiomeFillOptions(true, true, 8);

        public BiomeFillOptions {
            if (chunksPerWave < 1) throw new IllegalArgumentException("chunksPerWave");
        }
    }

    /** A Y/Z/X quart column. Null cells preserve the current biome on the owning chunk thread. */
    public record ColumnBiome(long chunkKey, @Nullable Biome[] cells) {
        public ColumnBiome {
            cells = cells.clone();
        }

        @Override public @Nullable Biome[] cells() { return cells.clone(); }

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof ColumnBiome o
                    && chunkKey == o.chunkKey
                    && Arrays.equals(cells, o.cells);
        }

        @Override
        public int hashCode() {
            return 31 * Long.hashCode(chunkKey) + Arrays.hashCode(cells);
        }

        @Override
        public String toString() {
            return "ColumnBiome[chunkKey=" + chunkKey + ", cells=" + Arrays.toString(cells) + "]";
        }
    }

    private record ChunkWork(int chunkX, int chunkZ, Consumer<LevelChunk> mutation) {}

    private final AetherScheduler scheduler;
    private final NativePacketAccess packets;
    private final AsyncChunkLease leases = new AsyncChunkLease();
    private final LifecycleListener lifecycleListener = new LifecycleListener();

    public WorldEditEngine(AetherScheduler scheduler, PacketTransport transport) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.packets = Objects.requireNonNull(transport, "transport").sessions().requireCapability(NativePacketAccess.class);
    }

    public CompletableFuture<EditResult> pasteTemplate(
            World world, int anchorX, int anchorY, int anchorZ,
            StructureRotation rotation, ChunkTemplate template, PasteOptions options
    ) {
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(options, "options");
        BlockEditBatch batch = template.toEditBatch(anchorX, anchorY, anchorZ, rotation, options.skipAir());
        return applyBatch(world, batch, options);
    }

    public CompletableFuture<EditResult> applyBatch(World world, BlockEditBatch batch, PasteOptions options) {
        return applyBatchWithBiomes(world, batch, List.of(), options);
    }

    /** Applies block edits and optional biome columns in one chunk visit, relight, and packet broadcast. */
    public CompletableFuture<EditResult> applyBatchWithBiomes(
            World world, BlockEditBatch batch, List<ColumnBiome> columnBiomes, PasteOptions options
    ) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(columnBiomes, "columnBiomes");
        Objects.requireNonNull(options, "options");
        long startNanos = System.nanoTime();
        if (batch.isEmpty() && columnBiomes.isEmpty()) {
            return CompletableFuture.completedFuture(new EditResult(0, 0, 0, System.nanoTime() - startNanos, new long[0]));
        }
        ServerLevel level = ((CraftWorld) world).getHandle();
        boolean immediateDelta = options.notifyViewers() && !options.relight();
        AtomicInteger writtenTotal = new AtomicInteger();
        Long2ObjectOpenHashMap<@Nullable Biome[]> biomeByChunk = indexBiomes(level, columnBiomes);
        List<ChunkWork> jobs = buildCombinedJobs(level, batch, biomeByChunk, immediateDelta, writtenTotal);
        return runLeasedPipeline(world, level, jobs, writtenTotal, options, true, startNanos, null);
    }

    private Long2ObjectOpenHashMap<@Nullable Biome[]> indexBiomes(ServerLevel level, List<ColumnBiome> columnBiomes) {
        int expected = level.getHeight() * 4;
        Long2ObjectOpenHashMap<@Nullable Biome[]> map = new Long2ObjectOpenHashMap<>(columnBiomes.size());
        for (ColumnBiome cb : columnBiomes) {
            if (cb.cells.length != expected) throw new IllegalArgumentException("Invalid column");
            if (map.put(cb.chunkKey(), cb.cells) != null) throw new IllegalArgumentException("Duplicate biome column");
        }
        return map;
    }

    private List<ChunkWork> buildCombinedJobs(
            ServerLevel level, BlockEditBatch batch, Long2ObjectOpenHashMap<@Nullable Biome[]> biomeByChunk,
            boolean immediateDelta, AtomicInteger writtenTotal
    ) {
        List<ChunkWork> jobs = new ArrayList<>(batch.chunkCount() + biomeByChunk.size());
        for (BlockEditBatch.ChunkEdits edits : batch.rawChunks().values()) {
            long key = PackedPos.packChunk(edits.chunkX, edits.chunkZ);
            @Nullable Biome[] biomes = biomeByChunk.remove(key);
            jobs.add(new ChunkWork(edits.chunkX, edits.chunkZ, chunk -> {
                writtenTotal.addAndGet(ChunkSectionWriter.applyChunkEdits(level, chunk, edits, immediateDelta && biomes == null, packets));
                if (biomes != null) {
                    ChunkBiomeWriter.restoreBiomes(level, chunk, biomes, null);
                    if (immediateDelta) ChunkSectionWriter.broadcastFullChunk(level, chunk, packets);
                }
            }));
        }
        for (var it = biomeByChunk.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            var entry = it.next();
            long key = entry.getLongKey();
            @Nullable Biome[] biomes = entry.getValue();
            jobs.add(new ChunkWork(PackedPos.chunkX(key), PackedPos.chunkZ(key),
                    chunk -> ChunkBiomeWriter.restoreBiomes(level, chunk, biomes, immediateDelta ? packets : null)));
        }
        return jobs;
    }

    public CompletableFuture<EditResult> clearChunks(
            World world, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ, PasteOptions options
    ) {
        return clear(world, rectangle(minChunkX, minChunkZ, maxChunkX, maxChunkZ), true, new ClearOptions(false, null), options);
    }

    public CompletableFuture<EditResult> clearChunks(World world, int x0, int z0, int x1, int z1, ClearOptions options) {
        return clear(world, rectangle(x0, z0, x1, z1), true, options, PasteOptions.ISLAND_CLEAR);
    }

    public CompletableFuture<EditResult> clearChunkSet(World world, long[] keys, ClearOptions options) {
        return clear(world, keys, false, options, PasteOptions.ISLAND_CLEAR);
    }

    /** Purges disk entity sectors that have no backing chunk data (or clears loaded non-players if loaded concurrently). */
    public CompletableFuture<Integer> purgeOrphanEntityChunks(World world, long[] keys) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(keys, "keys");
        return RegionStorageProbe.purgeOrphanEntityChunks(
                world, ((CraftWorld) world).getHandle(), keys, scheduler, leases, ChunkSectionWriter::discardNonPlayers);
    }

    private CompletableFuture<EditResult> clear(
            World world, long[] keys, boolean uniqueKeys, ClearOptions clear, PasteOptions options
    ) {
        long startNanos = System.nanoTime();
        ServerLevel level = ((CraftWorld) world).getHandle();
        Holder<net.minecraft.world.level.biome.Biome> resetHolder = clear.resetBiome() != null
                ? CraftBiome.bukkitToMinecraftHolder(clear.resetBiome()) : null;
        AtomicInteger clearedTotal = new AtomicInteger();
        Consumer<LevelChunk> task = chunk -> {
            if (clear.clearEntities()) ChunkSectionWriter.discardNonPlayers(level, chunk);
            clearedTotal.addAndGet(ChunkSectionWriter.clearLoadedChunk(level, chunk, resetHolder));
            if (options.notifyViewers() && !options.relight()) ChunkSectionWriter.broadcastFullChunk(level, chunk, packets);
        };
        List<ChunkWork> jobs = uniqueKeys ? jobsUnique(keys, task) : jobs(keys, task);
        return runLeasedPipeline(world, level, jobs, clearedTotal, options, false, startNanos, null);
    }

    /** Previews the exact set of columns eligible for this fill, without changing their contents. */
    public CompletableFuture<BiomeFillPlan> planBiomeFill(World world, RegionBox box, BiomeFillOptions options) {
        return BiomeFillPlan.prepare(world, box, options, scheduler::runAsync);
    }

    public CompletableFuture<EditResult> fillBiomes(World world, RegionBox box, Biome biome, BiomeFillOptions options) {
        return planBiomeFill(world, box, options).thenCompose(plan -> fillBiomes(world, plan, biome));
    }

    /** Commits the quoted selection only. Any missing planned column rolls back the whole edit. */
    public CompletableFuture<EditResult> fillBiomes(World world, BiomeFillPlan plan, Biome biome) {
        return fill(world, plan.checkedKeys(world), true, plan.box(), biome, plan.options());
    }

    /** Explicit chunk keys, unlike a selection box, already designate the required columns. */
    public CompletableFuture<EditResult> fillBiomes(World world, long[] keys, Biome biome, BiomeFillOptions options) {
        return fill(world, keys, false, null, biome, options);
    }

    /** Restores a full chunk column of quart cells, ordered Y, Z, then X. */
    public CompletableFuture<EditResult> restoreBiomes(World world, long key, Biome[] cells) {
        if (cells.length != (world.getMaxHeight() - world.getMinHeight()) * 4) throw new IllegalArgumentException("Invalid column");
        Biome[] data = cells.clone();
        var level = ((CraftWorld) world).getHandle();
        var work = jobsUnique(new long[]{key}, chunk -> ChunkBiomeWriter.restoreBiomes(level, chunk, data, packets));
        return runLeasedPipeline(world, level, work, new AtomicInteger(), PasteOptions.FAST, true, System.nanoTime(), null);
    }

    private CompletableFuture<EditResult> fill(
            World world, long[] keys, boolean uniqueKeys, @Nullable RegionBox box, Biome biome, BiomeFillOptions options
    ) {
        ServerLevel level = ((CraftWorld) world).getHandle();
        Holder<net.minecraft.world.level.biome.Biome> holder = CraftBiome.bukkitToMinecraftHolder(biome);
        var undo = new ConcurrentLinkedQueue<ChunkWork>();
        var transport = options.notifyViewers() ? packets : null;
        Consumer<LevelChunk> task = chunk -> {
            int cx = chunk.getPos().x(), cz = chunk.getPos().z();
            var before = ChunkBiomeWriter.captureBiomeContainers(chunk);
            undo.add(new ChunkWork(cx, cz, target -> ChunkBiomeWriter.restoreBiomeContainers(level, target, before, transport)));
            ChunkBiomeWriter.fillBiomes(level, chunk, holder, box, transport);
        };
        var work = uniqueKeys ? jobsUnique(keys, task) : jobs(keys, task);
        var waves = new PasteOptions(false, false, false, options.chunksPerWave());
        return runLeasedPipeline(world, level, work, new AtomicInteger(), waves, options.generateMissing(), System.nanoTime(), undo);
    }

    private static List<ChunkWork> jobsUnique(long[] uniqueKeys, Consumer<LevelChunk> mutation) {
        List<ChunkWork> jobs = new ArrayList<>(uniqueKeys.length);
        for (long key : uniqueKeys) jobs.add(new ChunkWork(PackedPos.chunkX(key), PackedPos.chunkZ(key), mutation));
        return jobs;
    }

    private static List<ChunkWork> jobs(long[] keys, Consumer<LevelChunk> mutation) {
        List<ChunkWork> jobs = new ArrayList<>(keys.length);
        new LongOpenHashSet(keys).forEach((long key) ->
                jobs.add(new ChunkWork(PackedPos.chunkX(key), PackedPos.chunkZ(key), mutation)));
        return jobs;
    }

    static long[] rectangle(int x0, int z0, int x1, int z1) {
        int minX = Math.min(x0, x1), maxX = Math.max(x0, x1);
        int minZ = Math.min(z0, z1), maxZ = Math.max(z0, z1);
        long width = (long) maxX - minX + 1, depth = (long) maxZ - minZ + 1;
        if (width > 1_048_576 / depth) throw new IllegalArgumentException("Edit exceeds 1048576 chunks");
        long[] keys = new long[(int) (width * depth)];
        int idx = 0;
        for (int dz = 0; dz < depth; dz++) {
            for (int dx = 0; dx < width; dx++) keys[idx++] = PackedPos.packChunk(minX + dx, minZ + dz);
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
                .thenCompose(ignored -> executeWaves(world, level, jobs, options.chunksPerWave(), generateMissing, touched))
                .thenCompose(ignored -> {
                    if (undo != null) requireCompleteFill(jobs.size(), touched.size());
                    return finishPipeline(world, level, new ArrayList<>(touched), blocksTotal, options, startNanos);
                });
        if (undo != null) {
            pipeline = pipeline.exceptionallyCompose(error -> {
                var previous = new ArrayList<>(undo);
                var restored = new ConcurrentLinkedQueue<ChunkPos>();
                return executeWaves(world, level, previous, options.chunksPerWave(), generateMissing, restored)
                        .thenRun(() -> requireCompleteFill(previous.size(), restored.size()))
                        .handle((ignored, failure) -> {
                            if (failure != null) error.addSuppressed(failure);
                            throw new java.util.concurrent.CompletionException(error);
                        });
            });
        }
        pipeline.whenComplete((ignoredRes, ignoredErr) -> lease.release().run());
        return pipeline.copy();
    }

    static void requireCompleteFill(int requested, int touched) {
        if (requested != touched) throw new IllegalStateException("Incomplete biome fill: " + touched + "/" + requested);
    }

    private CompletableFuture<Void> executeWaves(
            World world, ServerLevel level, List<ChunkWork> jobs, int waveSize,
            boolean generateMissing, ConcurrentLinkedQueue<ChunkPos> touched
    ) {
        return ChunkWaves.run(jobs.size(), waveSize, scheduler::runAsync,
                i -> scheduleChunkMutation(world, level, jobs.get(i), generateMissing, touched));
    }

    private CompletableFuture<Void> scheduleChunkMutation(
            World world, ServerLevel level, ChunkWork job, boolean generateMissing, ConcurrentLinkedQueue<ChunkPos> touched
    ) {
        if (TickThread.isTickThreadFor(level, job.chunkX(), job.chunkZ())) {
            LevelChunk loaded = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(job.chunkX(), job.chunkZ());
            if (loaded != null) {
                job.mutation().accept(loaded);
                touched.add(loaded.getPos());
                return CompletableFuture.completedFuture(null);
            }
        }
        return world.getChunkAtAsync(job.chunkX(), job.chunkZ(), generateMissing).thenCompose(chunk -> {
            if (chunk == null && !generateMissing) return CompletableFuture.completedFuture(null);
            if (chunk == null) throw new IllegalStateException("Missing edit chunk");
            return scheduler.supplyAtChunk(world, job.chunkX(), job.chunkZ(), () -> {
                LevelChunk nms = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(job.chunkX(), job.chunkZ());
                if (nms == null) throw new IllegalStateException("Edit chunk unloaded before mutation");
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
                        .whenComplete((ignored, err) -> {
                            if (err != null) {
                                result.completeExceptionally(err);
                                return;
                            }
                            result.complete(
                                    new EditResult(touched.size(), blocksTotal.get(), totalRelit, System.nanoTime() - startNanos, keys)
                            );
                        })
        );
        return result;
    }

    private CompletableFuture<Void> scheduleBroadcast(World world, ServerLevel level, ChunkPos relitPos) {
        return scheduler.supplyAtChunk(world, relitPos.x(), relitPos.z(), () -> {
            LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(relitPos.x(), relitPos.z());
            if (chunk != null) ChunkSectionWriter.broadcastFullChunk(level, chunk, packets);
            return (Void) null;
        });
    }
}
