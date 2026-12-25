package com.aether.benchmarks;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.world.chunk.AetherChunk;
import com.aether.engine.world.chunk.AetherWorld;
import com.aether.engine.world.chunk.AetherWorldManager;
import com.aether.engine.world.chunk.ChunkKey;
import com.aether.engine.world.chunk.ConcurrentLongTable;
import com.aether.gameplay.managedblock.ManagedBlockService;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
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

import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Measures slot read latency on {@link AetherChunk}, world lookup latency on {@link AetherWorldManager},
 * lock-free {@link ConcurrentLongTable} lookups, and {@link ManagedBlockService#isProtected} hits.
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
    private static final int BLOCK_X = 68;
    private static final int BLOCK_Y = 64;
    private static final int BLOCK_Z = -44;
    private static final long BLOCK_POS = PackedPos.packBlock(BLOCK_X, BLOCK_Y, BLOCK_Z);

    private @Nullable AetherWorldManager manager;
    private @Nullable AetherChunk chunk;
    private @Nullable ChunkKey<String> key;
    private @Nullable ChunkKey<ConcurrentLongTable<String>> tableKey;
    private @Nullable ResourceScope scope;
    private @Nullable ManagedBlockService managedBlocks;

    @Setup(Level.Trial)
    public void setUp() {
        AetherWorldManager mgr = new AetherWorldManager();
        ChunkKey<String> slotKey = mgr.keys().register("bench:bucket", () -> "active", null, null, null, true);
        ChunkKey<ConcurrentLongTable<String>> longTableKey = mgr.keys().register(
                "bench:long_table", () -> ConcurrentLongTable.withCapacity(4), null, null, null, true
        );
        AetherWorld world = mgr.world(WORLD_ID);
        AetherChunk target = world.getOrCreateChunk(CHUNK_KEY);
        target.getOrCreate(slotKey);
        target.getOrCreate(longTableKey).put(BLOCK_POS, "present");

        Plugin plugin = (Plugin) Proxy.newProxyInstance(
                Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> "getName".equals(method.getName()) ? "AetherBench" : null
        );
        World worldStub = (World) Proxy.newProxyInstance(
                World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> WORLD_ID;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> WORLD_ID.hashCode();
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
        ResourceScope resScope = new ResourceScope(err -> {
            throw new AssertionError(err);
        });
        AetherScheduler scheduler = new AetherScheduler(plugin, resScope);
        ManagedBlockService service = new ManagedBlockService(plugin, scheduler, mgr, null, null);
        service.protect("bench", worldStub, BLOCK_X, BLOCK_Y, BLOCK_Z, null);

        this.manager = mgr;
        this.chunk = target;
        this.key = slotKey;
        this.tableKey = longTableKey;
        this.scope = resScope;
        this.managedBlocks = service;
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (managedBlocks != null) {
            managedBlocks.close();
        }
        if (scope != null) {
            scope.close();
        }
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
    public @Nullable String worldFindAndLongTableHit() {
        AetherChunk found = manager.findChunk(WORLD_ID, CHUNK_KEY);
        if (found == null) {
            return null;
        }
        ConcurrentLongTable<String> table = found.get(tableKey);
        return table != null ? table.get(BLOCK_POS) : null;
    }

    @Benchmark
    public boolean managedBlockIsProtectedHit() {
        return managedBlocks.isProtected(WORLD_ID, BLOCK_X, BLOCK_Y, BLOCK_Z);
    }
}
