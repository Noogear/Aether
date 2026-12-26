package com.aether.engine.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.EventLoop;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Compares per-viewer and production write/flush scheduling using two real Netty event loops. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 4, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m", "-Dio.netty.leakDetection.level=disabled"})
@State(Scope.Thread)
public class EventLoopFanOutComparison {
    @Param({"5", "6", "8", "16", "64"}) public int viewers;

    private final EventLoop[] loops = {new DefaultEventLoop(), new DefaultEventLoop()};
    private final List<Viewer> targets = new ArrayList<>();
    private final ReferenceOpenHashSet<Object> dirty = new ReferenceOpenHashSet<>();
    private final ByteBuf payload = PooledByteBufAllocator.DEFAULT.buffer(128, 128).writeZero(128);
    private final int[] offsets = {0, 128};

    private static final class Viewer {
        final EventLoop loop;
        int bytes;
        int flushes;
        Viewer(EventLoop loop) { this.loop = loop; }
    }

    private final EventLoopFanOutBatcher.TargetOps<Viewer> ops = new EventLoopFanOutBatcher.TargetOps<>() {
        @Override public EventLoop eventLoopOf(Viewer target) { return target.loop; }

        @Override public void writeSingle(Viewer target, ByteBuf data, int[] indices, @Nullable ByteBuf delimiter, boolean flush) {
            var retained = data.retainedDuplicate();
            target.loop.execute(() -> {
                target.bytes += retained.readableBytes();
                retained.release();
            });
        }

        @Override public void writeBorrowedOnLoop(Viewer target, ByteBuf data, int[] indices, @Nullable ByteBuf delimiter, boolean flush) {
            target.bytes += data.readableBytes();
        }

        @Override public void flushSingle(Viewer target) { target.loop.execute(() -> flushOnLoop(target)); }
        @Override public void flushOnLoop(Viewer target) { target.flushes++; }
        @Override public void onBatchWriteFailure(Viewer target, RuntimeException failure) { throw failure; }
    };

    @Setup
    public void setup() {
        for (int i = 0; i < viewers; i++) targets.add(new Viewer(loops[i % loops.length]));
    }

    @Benchmark
    public int perViewer() {
        for (Viewer target : targets) {
            ops.writeSingle(target, payload, offsets, null, false);
            dirty.add(target);
        }
        for (Object target : dirty) ops.flushSingle((Viewer) target);
        return drain();
    }

    @Benchmark
    public int grouped() {
        EventLoopFanOutBatcher.dispatchWrite(targets, payload, offsets, null, false, ops, dirty::add);
        EventLoopFanOutBatcher.flushMixed(dirty, ops);
        return drain();
    }

    private int drain() {
        // Only the JMH driver waits. The two FIFO barriers include all scheduled writes and flushes.
        var first = loops[0].submit(() -> {});
        var second = loops[1].submit(() -> {});
        first.syncUninterruptibly();
        second.syncUninterruptibly();
        dirty.clear();
        int total = 0;
        for (var viewer : targets) {
            if (viewer.flushes != 1) throw new IllegalStateException("Unexpected flush count");
            viewer.flushes = 0;
            total += viewer.bytes;
            viewer.bytes = 0;
        }
        if (total != 128 * viewers || payload.refCnt() != 1) throw new IllegalStateException("Incomplete write");
        return total;
    }

    @TearDown
    public void close() {
        for (var loop : loops) loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        payload.release();
    }
}
