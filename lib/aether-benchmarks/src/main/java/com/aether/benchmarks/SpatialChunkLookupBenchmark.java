package com.aether.benchmarks;

import com.aether.core.spatial.PackedPos;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

/**
 * Verifies {@code BENCH-01} (0 B/op) and {@code BENCH-03} (O(1) scaling from N=100 to N=10,000)
 * on primitive packed coordinates and chunk-keyed spatial index lookups.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class SpatialChunkLookupBenchmark {

    @Param({"100", "10000"})
    public int n;

    private Long2ObjectOpenHashMap<Object> chunkIndex = new Long2ObjectOpenHashMap<>();
    private long[] probeKeys = new long[0];
    private int cursor;

    @Setup(Level.Trial)
    public void setUp() {
        chunkIndex = new Long2ObjectOpenHashMap<>(n * 2);
        probeKeys = new long[n];
        Object sentinel = new Object();
        int side = Math.max(1, (int) Math.sqrt(n));
        for (int i = 0; i < n; i++) {
            int cx = (i % side) - (side / 2);
            int cz = (i / side) - (side / 2);
            long key = PackedPos.packChunk(cx, cz);
            chunkIndex.put(key, sentinel);
            probeKeys[i] = key;
        }
        cursor = 0;
    }

    @Benchmark
    public @Nullable Object spatialChunkLookupScale() {
        int idx = cursor++;
        if (idx >= probeKeys.length) {
            cursor = 1;
            idx = 0;
        }
        return chunkIndex.get(probeKeys[idx]);
    }

    @Benchmark
    public long packedPosBlockAndChunkRoundTrip() {
        int i = cursor++;
        int x = (i & 1023) - 512;
        int y = (i & 255) - 64;
        int z = ((i >>> 4) & 1023) - 512;
        long packed = PackedPos.packBlock(x, y, z);
        long chunk = PackedPos.packChunk(PackedPos.blockX(packed) >> 4, PackedPos.blockZ(packed) >> 4);
        return chunk ^ PackedPos.blockY(packed);
    }
}
