package com.aether.benchmarks;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.scene.SceneOcclusionCulling;
import com.aether.engine.world.chunk.AetherChunk;
import com.aether.engine.world.chunk.AetherWorld;
import com.aether.engine.world.chunk.AetherWorldManager;
import com.aether.engine.world.chunk.ChunkKey;
import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Measures slot read latency on {@link AetherChunk}, world lookup latency on {@link AetherWorldManager},
 * and bounded 3D DDA ray-occlusion latency on {@link SceneOcclusionCulling}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class ChunkAttachmentLookupBenchmark {

    private static final UUID WORLD_ID = new UUID(0xA37E_4000L, 1L);
    private static final long CHUNK_KEY = PackedPos.packChunk(4, -3);

    private @Nullable AetherWorldManager manager;
    private @Nullable AetherChunk chunk;
    private @Nullable ChunkKey<String> key;

    @Setup(Level.Trial)
    public void setUp() {
        AetherWorldManager mgr = AetherWorldManager.forStandalone();
        ChunkKey<String> slotKey = mgr.keys().register("bench:bucket", () -> "active", null, null, null, true);
        AetherWorld world = mgr.world(WORLD_ID);
        AetherChunk target = world.getOrCreateChunk(CHUNK_KEY);
        target.getOrCreate(slotKey);
        this.manager = mgr;
        this.chunk = target;
        this.key = slotKey;
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (manager != null) {
            manager.close();
        }
    }

    @Benchmark
    public @Nullable String chunkGetSlot() {
        return chunk.get(key);
    }

    @Benchmark
    public @Nullable String worldFindAndGetSlot() {
        AetherChunk found = manager.findChunk(WORLD_ID, CHUNK_KEY);
        return found != null ? found.get(key) : null;
    }

    @Benchmark
    public boolean occlusionDdaClearRay() {
        return SceneOcclusionCulling.isOccluded(0.5, 65.5, 0.5, 16.5, 65.5, 8.5, 48, (x, y, z) -> false);
    }
}
