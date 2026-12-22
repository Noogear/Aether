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
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.Chunk;
import org.bukkit.World;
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
    public record EditResult(int chunksTouched, int blocksWritten, int relitChunks, long elapsedNanos) {}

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
            return CompletableFuture.completedFuture(new EditResult(0, 0, 0, System.nanoTime() - startNanos));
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
        return runLeasedPipeline(world, level, jobs, writtenTotal, options, true, startNanos);
    }

    public CompletableFuture<EditResult> clearChunks(
            World world, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ, PasteOptions options
    ) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(options, "options");
        long startNanos = System.nanoTime();
        int x0 = Math.min(minChunkX, maxChunkX), x1 = Math.max(minChunkX, maxChunkX);
        int z0 = Math.min(minChunkZ, maxChunkZ), z1 = Math.max(minChunkZ, maxChunkZ);
        ServerLevel level = ((CraftWorld) world).getHandle();
        AtomicInteger clearedTotal = new AtomicInteger();
        List<ChunkWork> jobs = new ArrayList<>((x1 - x0 + 1) * (z1 - z0 + 1));
        for (int cx = x0; cx <= x1; cx++) {
            for (int cz = z0; cz <= z1; cz++) {
                jobs.add(new ChunkWork(cx, cz, chunk -> {
                    int cleared = ChunkSectionWriter.clearLoadedChunk(level, chunk);
                    clearedTotal.addAndGet(cleared);
                    if (cleared > 0 && options.notifyViewers() && !options.relight()) {
                        ChunkSectionWriter.broadcastFullChunk(level, chunk, packets);
                    }
                }));
            }
        }
        return runLeasedPipeline(world, level, jobs, clearedTotal, options, false, startNanos);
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
            AtomicInteger blocksTotal, PasteOptions options, boolean generateMissing, long startNanos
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
        pipeline.whenComplete((ignoredRes, ignoredErr) -> lease.release().run());
        return pipeline;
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
        CompletableFuture<Void> done = new CompletableFuture<>();
        world.getChunkAtAsync(job.chunkX(), job.chunkZ(), generateMissing).whenComplete((chunk, loadErr) -> {
            if (loadErr != null) {
                done.completeExceptionally(loadErr);
                return;
            }
            if (chunk == null) {
                done.complete(null);
                return;
            }
            applyLoadedChunk(world, chunk, job, touched, done);
        });
        return done;
    }

    private void applyLoadedChunk(
            World world, Chunk chunk, ChunkWork job, ConcurrentLinkedQueue<ChunkPos> touched, CompletableFuture<Void> done
    ) {
        // getChunkAtAsync already completes on the owning region tick thread, so runAtChunk executes inline with zero ticket gap
        scheduler.runAtChunk(world, job.chunkX(), job.chunkZ(), () -> {
            try {
                if (chunk instanceof CraftChunk craft
                        && craft.getHandle(ChunkStatus.FULL) instanceof LevelChunk nms) {
                    job.mutation().accept(nms);
                    touched.add(nms.getPos());
                }
                done.complete(null);
            } catch (Throwable t) {
                done.completeExceptionally(t);
                if (t instanceof Error err) throw err;
            }
        });
    }

    private CompletableFuture<EditResult> finishPipeline(
            World world, ServerLevel level, List<ChunkPos> touched,
            AtomicInteger blocksTotal, PasteOptions options, long startNanos
    ) {
        if (!options.relight() || touched.isEmpty()) {
            return CompletableFuture.completedFuture(
                    new EditResult(touched.size(), blocksTotal.get(), 0, System.nanoTime() - startNanos)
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
                                new EditResult(touched.size(), blocksTotal.get(), totalRelit, System.nanoTime() - startNanos)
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
