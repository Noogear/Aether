package com.aether.engine.world;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.starlight.light.StarLightLightingProvider;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.runtime.AetherScheduler;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.World;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.craftbukkit.CraftWorld;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Folia-native, non-blocking, wave-throttled asynchronous world edit, template paste, and island reset engine.
 * Combines deadlock-free {@link AsyncChunkLease} overlap serialization, {@code chunksPerWave} throttling,
 * {@link AetherScheduler#runAtChunk}, zero-wrapper {@link ChunkSectionWriter}, Moonrise
 * {@link StarLightLightingProvider#starlight$serverRelightChunks}, and {@link PacketTransport} zero-copy fan-out.
 */
@ThreadSafe
public final class WorldEditEngine {

    public record PasteOptions(boolean skipAir, boolean relight, boolean notifyViewers, int chunksPerWave) {
        public static final PasteOptions FAST = new PasteOptions(true, false, true, 16);
        public static final PasteOptions ISLAND_PASTE = new PasteOptions(true, true, true, 8);
        public static final PasteOptions ISLAND_CLEAR = new PasteOptions(false, true, true, 16);

        public PasteOptions {
            if (chunksPerWave <= 0) throw new IllegalArgumentException("chunksPerWave must be positive: " + chunksPerWave);
        }
    }

    public record EditResult(int chunksTouched, int blocksWritten, int relitChunks, long elapsedNanos) {}

    private record ChunkWork(int chunkX, int chunkZ, Consumer<LevelChunk> mutation) {}

    private final AetherScheduler scheduler;
    private final NativePacketAccess packets;
    private final AsyncChunkLease leases = new AsyncChunkLease();

    public WorldEditEngine(AetherScheduler scheduler, PacketTransport transport) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.packets = PacketTransport.internalAccess(Objects.requireNonNull(transport, "transport"));
    }

    public CompletableFuture<EditResult> pasteTemplate(
            World world, int anchorX, int anchorY, int anchorZ, ChunkTemplate template, PasteOptions options
    ) {
        return pasteTemplate(world, anchorX, anchorY, anchorZ, StructureRotation.NONE, template, options);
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
        return runLeasedPipeline(world, level, jobs, writtenTotal, options, startNanos);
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
        return runLeasedPipeline(world, level, jobs, clearedTotal, options, startNanos);
    }

    AsyncChunkLease leases() { return leases; }

    private CompletableFuture<EditResult> runLeasedPipeline(
            World world, ServerLevel level, List<ChunkWork> jobs,
            AtomicInteger blocksTotal, PasteOptions options, long startNanos
    ) {
        long[] keys = new long[jobs.size()];
        List<ChunkPos> touched = new ArrayList<>(jobs.size());
        for (int i = 0; i < jobs.size(); i++) {
            ChunkWork job = jobs.get(i);
            keys[i] = PackedPos.packChunk(job.chunkX(), job.chunkZ());
            touched.add(new ChunkPos(job.chunkX(), job.chunkZ()));
        }
        AsyncChunkLease.Reservation lease = leases.reserve(world.getUID(), keys);
        CompletableFuture<EditResult> pipeline = lease.ready()
                .thenCompose(ignored -> executeWaves(world, level, jobs, 0, options.chunksPerWave()))
                .thenCompose(ignored -> finishPipeline(world, level, touched, blocksTotal, options, startNanos));
        pipeline.whenComplete((ignoredRes, ignoredErr) -> lease.release().run());
        return pipeline;
    }

    private CompletableFuture<Void> executeWaves(
            World world, ServerLevel level, List<ChunkWork> jobs, int offset, int waveSize
    ) {
        if (offset >= jobs.size()) return CompletableFuture.completedFuture(null);
        int end = Math.min(offset + waveSize, jobs.size());
        List<CompletableFuture<Void>> waveFutures = new ArrayList<>(end - offset);
        for (int i = offset; i < end; i++) {
            waveFutures.add(scheduleChunkMutation(world, level, jobs.get(i)));
        }
        CompletableFuture<Void> waveDone = CompletableFuture.allOf(waveFutures.toArray(CompletableFuture[]::new));
        return end >= jobs.size() ? waveDone : waveDone.thenCompose(ignored -> executeWaves(world, level, jobs, end, waveSize));
    }

    private CompletableFuture<Void> scheduleChunkMutation(World world, ServerLevel level, ChunkWork job) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        world.getChunkAtAsync(job.chunkX(), job.chunkZ()).whenComplete((ignoredChunk, loadErr) -> {
            if (loadErr != null) {
                done.completeExceptionally(loadErr);
                return;
            }
            scheduler.runAtChunk(world, job.chunkX(), job.chunkZ(), () -> {
                try {
                    LevelChunk nms = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(job.chunkX(), job.chunkZ());
                    if (nms != null) job.mutation().accept(nms);
                    done.complete(null);
                } catch (Throwable t) {
                    done.completeExceptionally(t);
                    if (t instanceof Error err) throw err;
                }
            });
        });
        return done;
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
        StarLightLightingProvider light = level.getChunkSource().getLightEngine();
        light.starlight$serverRelightChunks(
                touched,
                relitPos -> {
                    if (options.notifyViewers()) {
                        scheduler.runAtChunk(world, relitPos.x(), relitPos.z(), () -> {
                            LevelChunk chunk = ((ChunkSystemLevel) level).moonrise$getFullChunkIfLoaded(relitPos.x(), relitPos.z());
                            if (chunk != null) ChunkSectionWriter.broadcastFullChunk(level, chunk, packets);
                        });
                    }
                },
                totalRelit -> result.complete(
                        new EditResult(touched.size(), blocksTotal.get(), totalRelit, System.nanoTime() - startNanos)
                )
        );
        return result;
    }
}
