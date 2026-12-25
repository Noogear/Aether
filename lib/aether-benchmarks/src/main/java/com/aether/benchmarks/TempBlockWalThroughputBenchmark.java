package com.aether.benchmarks;

import com.aether.core.spatial.PackedPos;
import com.aether.gameplay.managedblock.TempBlockWal;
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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Measures amortized append-only {@link TempBlockWal} write latency and allocation with 100,000
 * live entries seeded into the initial snapshot.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class TempBlockWalThroughputBenchmark {

    private static final UUID WORLD_ID = new UUID(0xA37E_4001L, 7L);
    private static final int SEED_COUNT = 100_000;

    private @Nullable Path tempDir;
    private @Nullable TempBlockWal wal;
    private long cursor;

    @Setup(Level.Trial)
    public void setUp() throws IOException {
        Path dir = Files.createTempDirectory("aether-wal-bench");
        Path file = dir.resolve("temp-blocks.wal");
        TempBlockWal instance = new TempBlockWal(file);
        List<TempBlockWal.SavedBlock> seed = new ArrayList<>(SEED_COUNT);
        for (int i = 0; i < SEED_COUNT; i++) {
            seed.add(new TempBlockWal.SavedBlock(WORLD_ID, PackedPos.packBlock(i & 1023, 64, i >>> 10), "minecraft:stone"));
        }
        instance.compact(seed);
        this.tempDir = dir;
        this.wal = instance;
        this.cursor = 0L;
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        if (wal != null) {
            Path file = wal.file();
            wal.close();
            Files.deleteIfExists(file);
        }
        if (tempDir != null) {
            Files.deleteIfExists(tempDir);
        }
    }

    @Benchmark
    public void appendPutAndRemove() {
        long packed = PackedPos.packBlock((int) (cursor++ & 511L), 64, 0);
        wal.appendPut(WORLD_ID, packed, "minecraft:stone");
        wal.appendRemove(WORLD_ID, packed);
    }
}
