package com.aether.comparison;

import com.aether.benchmarks.FlightPathBenchmark;

import de.bsommerfeld.pathetic.api.pathing.configuration.PathfinderConfiguration;
import de.bsommerfeld.pathetic.api.provider.NavigationPoint;
import de.bsommerfeld.pathetic.api.wrapper.PathPosition;
import de.bsommerfeld.pathetic.api.wrapper.PathVector;
import de.bsommerfeld.pathetic.engine.factory.AStarPathfinderFactory;
import java.util.List;
import java.util.function.IntSupplier;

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
public class PatheticBenchmark {
    private IntSupplier external;

    @Setup
    public void prepare() {
        NavigationPoint open = () -> true;
        NavigationPoint wall = () -> false;
        var offsets = List.of(new PathVector(1, 0, 0), new PathVector(-1, 0, 0),
                new PathVector(0, 1, 0), new PathVector(0, -1, 0),
                new PathVector(0, 0, 1), new PathVector(0, 0, -1));
        var cfg = PathfinderConfiguration.builder().async(false).fallback(true).maxIterations(32)
                .provider((p, c) -> FlightPathBenchmark.GRID.isPassable(p.getFlooredX(), p.getFlooredY(), p.getFlooredZ()) ? open : wall)
                .validationProcessors(List.of(c -> c.getNavigationPointProvider()
                        .getNavigationPoint(c.getCurrentPathPosition(), c.getEnvironmentContext()).isTraversable()))
                .neighborStrategy(() -> offsets).build();
        var finder = new AStarPathfinderFactory().createPathfinder(cfg);
        var start = new PathPosition(0, 0, 0);
        var end = new PathPosition(2, 0, 0);
        external = () -> {
            var result = finder.findPath(start, end).resultBlocking();
            return result.successful() ? result.getPath().length() - 1 : -1;
        };
        if (patheticFlight() != 4) throw new IllegalStateException("Unexpected detour length");
    }

    @Benchmark
    public int patheticFlight() {
        return external.getAsInt();
    }
}
