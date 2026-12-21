package com.aether.benchmarks;

import com.aether.gameplay.common.CooldownStore;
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

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Verifies {@code BENCH-01} and {@code BENCH-03} (O(1) scaling from N=100 to N=10,000 owners)
 * on Caffeine-backed {@link CooldownStore#remainingNanos}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class CooldownScaleBenchmark {

    @Param({"100", "10000"})
    public int n;

    private static final String ABILITY_KEY = "aether:dash";
    private CooldownStore store = new CooldownStore(CooldownStore.DEFAULT_MAX_OWNERS);
    private UUID[] players = new UUID[0];
    private int cursor;

    @Setup(Level.Trial)
    public void setUp() {
        store = new CooldownStore(Math.max(16_384, n * 2));
        players = new UUID[n];
        Duration cooldown = Duration.ofMinutes(10);
        for (int i = 0; i < n; i++) {
            UUID id = new UUID(0xA37E_0000L, i + 1L);
            players[i] = id;
            store.tryAcquire(id, ABILITY_KEY, cooldown);
        }
        cursor = 0;
    }

    @Benchmark
    public long cooldownRemainingLookupScale() {
        int idx = cursor++;
        if (idx >= players.length) {
            cursor = 1;
            idx = 0;
        }
        return store.remainingNanos(players[idx], ABILITY_KEY);
    }
}
