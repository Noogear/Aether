package com.aether.benchmarks;

import com.aether.engine.spatial.BoundedAStar3D;
import com.aether.engine.spatial.ObstacleAvoidance;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

/** Compares complete six-axis detours with a 32-expansion cap on the same bounded flight grid. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class FlightPathBenchmark {
    private final BoundedAStar3D workspace = new BoundedAStar3D();
    private final double[] output = new double[96];
    public static final ObstacleAvoidance.PassabilityGrid GRID = (x, y, z) -> Math.abs(x) <= 3
            && Math.abs(y) <= 3 && Math.abs(z) <= 3 && !(x == 1 && y == 0 && z == 0);
    @Setup
    public void verify() {
        if (localFlight() != 4) throw new IllegalStateException("Unexpected detour length");
    }

    @Benchmark
    public int localFlight() {
        return workspace.findPath(GRID, 0.5, 0.5, 0.5, 2.5, 0.5, 0.5, 32, output);
    }

}
