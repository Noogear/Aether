package com.aether.benchmarks;

import com.aether.engine.scene.SpatialFixture;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

/** Measures movement and radius queries with constant local density and increasing remote population. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
// Long samples amortize trial shutdown of up to 10,000 sessions in the GC profiler.
@Measurement(iterations = 5, time = 4, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class SpatialTrackingBenchmark {
    @Param({"100", "10000"})
    public int n;

    private SpatialFixture fixture;

    @Setup public void setUp() { fixture = new SpatialFixture(n); }
    @TearDown public void close() { fixture.close(); }

    @Benchmark public int nearbyPlayers() { return fixture.nearby(); }
    @Benchmark public int entityTracking() { return fixture.entities(); }
    @Benchmark public double movementSync() { return fixture.movement(); }
}
