package com.aether.engine.protocol;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.EventLoop;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.network.HandlerNames;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link EventLoopFanOutBatcher} coalesces both multi-viewer {@link EncodedPacketFrame}
 * writes and target flushes to 1 task per Netty {@code EventLoop} with zero {@link ByteBuf}
 * reference leaks and channel failure isolation using test-scoped {@code TargetOps<Channel>}.
 */
final class EventLoopFanOutBatcherTest {

    private static final EventLoopFanOutBatcher.TargetOps<Channel> CHANNEL_OPS =
            new EventLoopFanOutBatcher.TargetOps<>() {
                @Override
                public @Nullable EventLoop eventLoopOf(Channel ch) {
                    return ch.isActive() ? ch.eventLoop() : null;
                }

                @Override
                public void writeSingle(
                        Channel ch, ByteBuf payload, int[] offsets, @Nullable ByteBuf delimiter, boolean flushNow
                ) {
                    ByteBuf retained = payload.retainedDuplicate();
                    EventLoop loop = ch.eventLoop();
                    if (loop.inEventLoop()) {
                        EncodedPacketFrame.writeAggregatedOnLoop(ch, retained, offsets, delimiter, flushNow);
                        return;
                    }
                    try {
                        loop.execute(() -> {
                            if (!ch.isActive()) {
                                PreEncodedPacket.safeReleaseIfRetained(retained);
                                return;
                            }
                            EncodedPacketFrame.writeAggregatedOnLoop(ch, retained, offsets, delimiter, flushNow);
                        });
                    } catch (RejectedExecutionException rejected) {
                        PreEncodedPacket.safeReleaseIfRetained(retained);
                    }
                }

                @Override
                public void writeBorrowedOnLoop(
                        Channel ch, ByteBuf borrowed, int[] offsets, @Nullable ByteBuf delimiter, boolean flushNow
                ) {
                    if (ch.isActive()) {
                        EncodedPacketFrame.writeBorrowedChannelOnLoop(ch, borrowed, offsets, delimiter, flushNow);
                    }
                }

                @Override
                public void flushSingle(Channel ch) {
                    if (ch.isActive()) ch.flush();
                }

                @Override
                public void flushOnLoop(Channel ch) {
                    if (ch.isActive()) ch.flush();
                }

                @Override
                public void onBatchWriteFailure(Channel target, RuntimeException failure) {
                    // Expected in failure-isolation assertion
                }
            };

    private static final class CountingEventLoop extends DefaultEventLoop {
        final AtomicInteger externalSubmits = new AtomicInteger();

        @Override
        public void execute(Runnable task) {
            if (!inEventLoop()) externalSubmits.incrementAndGet();
            super.execute(task);
        }

        void resetCount() { externalSubmits.set(0); }

        void drain() throws Exception {
            CountDownLatch latch = new CountDownLatch(1);
            super.execute(latch::countDown);
            assertTrue(latch.await(3, TimeUnit.SECONDS));
        }
    }

    private static final class RecordingOutbound extends ChannelOutboundHandlerAdapter {
        final List<Integer> captured = new CopyOnWriteArrayList<>();
        final AtomicInteger flushes = new AtomicInteger();
        final AtomicBoolean failNextWrite = new AtomicBoolean();

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (failNextWrite.compareAndSet(true, false)) {
                ReferenceCountUtil.safeRelease(msg);
                throw new IllegalStateException("Simulated channel write failure");
            }
            if (msg instanceof ByteBuf buf) {
                try {
                    if (buf.readableBytes() == 1) captured.add((int) buf.readByte());
                    else captured.add(buf.readInt());
                } finally {
                    buf.release();
                }
            }
        }

        @Override
        public void flush(ChannelHandlerContext ctx) {
            flushes.incrementAndGet();
        }
    }

    @Test
    void coalescesWriteAndFlushPerEventLoopWithZeroByteBufLeaksAndFailureIsolation() throws Exception {
        DefaultEventLoop serverLoop = new DefaultEventLoop();
        CountingEventLoop loopA = new CountingEventLoop();
        CountingEventLoop loopB = new CountingEventLoop();
        LocalAddress addr = new LocalAddress("aether-fanout-" + UUID.randomUUID());
        Channel serverChannel = null;
        List<Channel> clientChannels = new ArrayList<>(12);
        List<RecordingOutbound> recorders = new ArrayList<>(12);

        try {
            serverChannel = new ServerBootstrap()
                    .group(serverLoop)
                    .channel(LocalServerChannel.class)
                    .childHandler(new ChannelInitializer<LocalChannel>() {
                        @Override protected void initChannel(LocalChannel ch) {}
                    })
                    .bind(addr).sync().channel();

            for (int i = 0; i < 12; i++) {
                CountingEventLoop loop = (i < 6) ? loopA : loopB;
                RecordingOutbound rec = new RecordingOutbound();
                Channel ch = new Bootstrap()
                        .group(loop)
                        .channel(LocalChannel.class)
                        .handler(new ChannelInitializer<LocalChannel>() {
                            @Override
                            protected void initChannel(LocalChannel c) {
                                c.pipeline().addLast("capture", rec);
                                c.pipeline().addLast(HandlerNames.ENCODER, new ChannelOutboundHandlerAdapter());
                            }
                        })
                        .connect(addr).sync().channel();
                clientChannels.add(ch);
                recorders.add(rec);
            }

            // 1. Multi-packet bundled write coalesced to 1 EventLoop task per IO thread (2 total instead of 12)
            ByteBuf agg = UnpooledByteBufAllocator.DEFAULT.buffer(16);
            agg.writeInt(0x1111).writeInt(0x2222);
            ByteBuf delim = Unpooled.unreleasableBuffer(Unpooled.wrappedBuffer(new byte[]{0x7F})).asReadOnly();
            EncodedPacketFrame bundled = new EncodedPacketFrame(agg, new int[]{0, 4, 8}, delim);
            var dirtyChannels = new ReferenceOpenHashSet<Object>();

            loopA.resetCount();
            loopB.resetCount();
            assertTrue(bundled.writeWithOpsForTest(clientChannels, CHANNEL_OPS, dirtyChannels::add));
            bundled.close();
            loopA.drain();
            loopB.drain();

            assertEquals(1, loopA.externalSubmits.get(), "6 viewers on loopA must coalesce to 1 write task");
            assertEquals(1, loopB.externalSubmits.get(), "6 viewers on loopB must coalesce to 1 write task");
            assertEquals(0, agg.refCnt(), "Aggregated ByteBuf must have zero leaked refs");
            assertEquals(12, dirtyChannels.size());
            for (RecordingOutbound rec : recorders) {
                assertEquals(List.of(0x7F, 0x1111, 0x2222, 0x7F), rec.captured);
                assertEquals(0, rec.flushes.get());
                rec.captured.clear();
            }

            // 2. EventLoopFanOutBatcher.flushMixed coalesces 12 dirty channels into 2 EventLoop flush tasks (1 per loop)
            loopA.resetCount();
            loopB.resetCount();
            EventLoopFanOutBatcher.flushMixed(dirtyChannels, CHANNEL_OPS);
            loopA.drain();
            loopB.drain();

            assertEquals(1, loopA.externalSubmits.get(), "6 dirty channels on loopA must coalesce to 1 flush task");
            assertEquals(1, loopB.externalSubmits.get(), "6 dirty channels on loopB must coalesce to 1 flush task");
            for (RecordingOutbound rec : recorders) {
                assertEquals(1, rec.flushes.get());
                rec.flushes.set(0);
            }

            // 3. Single-packet direct fan-out isolates one failing channel without dropping peers or leaking refs
            ByteBuf single = UnpooledByteBufAllocator.DEFAULT.buffer(8).writeInt(0x9999);
            EncodedPacketFrame singleFrame = new EncodedPacketFrame(single, new int[]{0, 4}, null);
            recorders.get(2).failNextWrite.set(true);

            loopA.resetCount();
            loopB.resetCount();
            assertTrue(singleFrame.writeWithOpsForTest(clientChannels, CHANNEL_OPS, null));
            singleFrame.close();
            loopA.drain();
            loopB.drain();

            assertEquals(1, loopA.externalSubmits.get());
            assertEquals(1, loopB.externalSubmits.get());
            assertEquals(0, single.refCnt(), "Single-packet ByteBuf must have zero leaked refs after channel error");
            for (int i = 0; i < 12; i++) {
                RecordingOutbound rec = recorders.get(i);
                if (i == 2) {
                    assertTrue(rec.captured.isEmpty());
                } else {
                    assertEquals(List.of(0x9999), rec.captured, "Healthy peer " + i + " must still receive frame");
                    assertEquals(1, rec.flushes.get());
                }
            }
        } finally {
            for (Channel ch : clientChannels) ch.close().syncUninterruptibly();
            if (serverChannel != null) serverChannel.close().syncUninterruptibly();
            loopA.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            loopB.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            serverLoop.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
