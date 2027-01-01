package com.aether.benchmarks;

import com.aether.engine.protocol.ItemPacketFixture;
import org.openjdk.jmh.annotations.*;

import java.util.concurrent.TimeUnit;

/** Measures copy-on-write decoration and the subscriber-free branch using actual server packet types. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 600, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 700, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class ItemOverlayBenchmark {
    private ItemPacketFixture packets;

    @Setup public void setup() { packets = new ItemPacketFixture(); }
    @Benchmark public Object disabled() { return packets.disabled(); }
    @Benchmark public Object single() { return packets.single(); }
    @Benchmark public Object full() { return packets.full(); }
    @Benchmark public Object creative() { return packets.strip(); }
}
