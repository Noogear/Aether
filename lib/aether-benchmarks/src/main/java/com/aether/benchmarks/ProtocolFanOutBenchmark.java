package com.aether.benchmarks;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

/**
 * Verifies {@code BENCH-01} (&lt;= 16 B/op) on zero-copy pooled Netty {@link ByteBuf#retainedDuplicate()}
 * multi-viewer fan-out matching {@code PreEncodedPacket}'s broadcast hot path.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m", "-Dio.netty.leakDetection.level=disabled"})
@State(Scope.Thread)
public class ProtocolFanOutBenchmark {

    private static final int VIEWERS = 16;
    private ByteBuf templateBuf = Unpooled.EMPTY_BUFFER;

    @Setup(Level.Trial)
    public void setUp() {
        templateBuf = PooledByteBufAllocator.DEFAULT.buffer(128, 128);
        for (int i = 0; i < 32; i++) templateBuf.writeInt(i * 31);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (templateBuf.refCnt() > 0) templateBuf.release();
    }

    @Benchmark
    @OperationsPerInvocation(VIEWERS)
    public int pooledByteBufFanOutPerViewer() {
        int totalBytes = 0;
        for (int i = 0; i < VIEWERS; i++) {
            ByteBuf dup = templateBuf.retainedDuplicate();
            totalBytes += dup.readableBytes();
            dup.release();
        }
        return totalBytes;
    }
}
