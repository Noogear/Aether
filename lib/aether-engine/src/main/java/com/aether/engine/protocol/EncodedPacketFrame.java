package com.aether.engine.protocol;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.internal.CompiledPacketFrame;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Single-allocation aggregated {@link ByteBuf} frame storing 1..N encoded Play packets via an offset table.
 * Coalesces multi-viewer fan-out by Netty {@link EventLoop} via {@link EventLoopFanOutBatcher} so each
 * IO thread receives at most 1 queued task and slices frames directly on its own thread.
 */
@ThreadSafe
final class EncodedPacketFrame implements CompiledPacketFrame {

    private static final Logger LOG = LoggerFactory.getLogger(EncodedPacketFrame.class);

    @FunctionalInterface
    interface PacketWriter {
        void encode(ByteBuf out, Packet<? super ClientGamePacketListener> packet);
    }

    private final ByteBuf payload;
    private final int[] offsets;
    private final @Nullable ByteBuf delimiter;
    private final AtomicInteger activeRefs = new AtomicInteger(1);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    EncodedPacketFrame(ByteBuf payload, int[] offsets, @Nullable ByteBuf delimiter) {
        this.payload = payload;
        this.offsets = offsets;
        this.delimiter = delimiter;
    }

    static EncodedPacketFrame encodeSingle(PacketWriter writer, Packet<? super ClientGamePacketListener> packet) {
        ByteBuf buf = PooledByteBufAllocator.DEFAULT.ioBuffer(128);
        try {
            writer.encode(buf, packet);
            return new EncodedPacketFrame(buf, new int[]{0, buf.readableBytes()}, null);
        } catch (Throwable failure) {
            ReferenceCountUtil.safeRelease(buf);
            throw failure;
        }
    }

    static EncodedPacketFrame encodeList(
            PacketWriter writer,
            List<Packet<? super ClientGamePacketListener>> packets,
            @Nullable ByteBuf delimiter
    ) {
        int count = packets.size();
        int[] offsets = new int[count + 1];
        int initialCapacity = Math.min(65_536, Math.max(96, count * 64));
        ByteBuf buf = PooledByteBufAllocator.DEFAULT.ioBuffer(initialCapacity);
        try {
            for (int i = 0; i < count; i++) {
                offsets[i] = buf.writerIndex();
                writer.encode(buf, packets.get(i));
            }
            offsets[count] = buf.writerIndex();
            return new EncodedPacketFrame(buf, offsets, delimiter);
        } catch (Throwable failure) {
            ReferenceCountUtil.safeRelease(buf);
            throw failure;
        }
    }

    @Override
    public int packetCount() {
        return offsets.length - 1;
    }

    @Override
    public boolean isBundled() {
        return delimiter != null;
    }

    @Override
    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            releaseRef();
        }
    }

    static final EventLoopFanOutBatcher.TargetOps<Connection> CONNECTION_OPS = new ConnectionOps();

    private static final class ConnectionOps implements EventLoopFanOutBatcher.TargetOps<Connection> {
        @Override
        public @Nullable EventLoop eventLoopOf(Connection conn) {
            if (!conn.isConnected()) return null;
            Channel ch = conn.channel;
            return ch != null ? ch.eventLoop() : null;
        }

        @Override
        public void writeSingle(
                Connection conn, ByteBuf payload, int[] offsets, @Nullable ByteBuf delimiter, boolean flushNow
        ) {
            dispatchSingleViewer(conn, payload, offsets, delimiter, flushNow);
        }

        @Override
        public void writeBorrowedOnLoop(
                Connection conn, ByteBuf borrowed, int[] offsets, @Nullable ByteBuf delimiter, boolean flushNow
        ) {
            if (!PreEncodedPacket.isPlayReady(conn)) return;
            writeBorrowedChannelOnLoop(conn.channel, borrowed, offsets, delimiter, flushNow);
        }

        @Override
        public void flushSingle(Connection conn) {
            if (conn.isConnected()) conn.flushChannel();
        }

        @Override
        public void flushOnLoop(Connection conn) {
            if (!conn.isConnected()) return;
            Channel ch = conn.channel;
            if (ch != null && ch.isActive()) ch.flush();
        }

        @Override
        public void onBatchWriteFailure(Connection target, RuntimeException failure) {
            LOG.warn("Failed writing batched packet frame to connection {}", target, failure);
        }
    }

    boolean writeToAll(List<Connection> targets, PreEncodedPacket.@Nullable FrameBatch frame) {
        if (!tryAcquire()) return false;
        try {
            boolean flushNow = (frame == null);
            EventLoopFanOutBatcher.dispatchWrite(targets, payload, offsets, delimiter, flushNow, CONNECTION_OPS, frame);
            return true;
        } finally {
            releaseRef();
        }
    }

    private static void dispatchSingleViewer(
            Connection conn, ByteBuf payload, int[] offsets, @Nullable ByteBuf delimiter, boolean flushNow
    ) {
        Channel channel = conn.channel;
        if (channel == null) return;
        ByteBuf retained = payload.retainedDuplicate();
        EventLoop loop = channel.eventLoop();
        if (loop.inEventLoop()) {
            writeAggregatedOnLoop(channel, retained, offsets, delimiter, flushNow);
            return;
        }
        try {
            loop.execute(() -> {
                if (!PreEncodedPacket.isPlayReady(conn)) {
                    PreEncodedPacket.safeReleaseIfRetained(retained);
                    return;
                }
                writeAggregatedOnLoop(channel, retained, offsets, delimiter, flushNow);
            });
        } catch (RejectedExecutionException rejected) {
            PreEncodedPacket.safeReleaseIfRetained(retained);
        } catch (Throwable failure) {
            PreEncodedPacket.safeReleaseIfRetained(retained);
            throw failure;
        }
    }

    static void writeBorrowedChannelOnLoop(
            Channel channel, ByteBuf borrowed,
            int[] offsets, @Nullable ByteBuf delimiter, boolean flushNow
    ) {
        ChannelHandlerContext ctx = PreEncodedPacket.resolveEncoderContext(channel);
        if (ctx != null) writeBorrowedToContext(ctx, channel, borrowed, offsets, delimiter, flushNow);
    }

    static void writeAggregatedOnLoop(
            Channel channel, ByteBuf aggregated,
            int[] offsets, @Nullable ByteBuf delimiter, boolean flush
    ) {
        ChannelHandlerContext ctx = PreEncodedPacket.resolveEncoderContext(channel);
        if (ctx == null) {
            PreEncodedPacket.safeReleaseIfRetained(aggregated);
            return;
        }
        writeAggregatedToContext(ctx, channel, aggregated, offsets, delimiter, flush);
    }

    /** Package-private seam executing {@link EventLoopFanOutBatcher#dispatchWrite} with custom target ops. */
    <T> boolean writeWithOpsForTest(
            List<T> targets, EventLoopFanOutBatcher.TargetOps<T> ops,
            EventLoopFanOutBatcher.@Nullable DirtySink<T> dirty
    ) {
        if (!tryAcquire()) return false;
        try {
            EventLoopFanOutBatcher.dispatchWrite(targets, payload, offsets, delimiter, dirty == null, ops, dirty);
            return true;
        } finally {
            releaseRef();
        }
    }

    /**
     * Package-private seam writing slices of {@code aggregated} (consuming caller's 1 ownership ref)
     * directly past {@code HandlerNames.ENCODER} with {@code voidPromise()} and
     * atomic bundle delimiter closing on synchronous failure.
     */
    static void writeAggregatedToContext(
            ChannelHandlerContext ctx, Channel channel, ByteBuf aggregated,
            int[] offsets, @Nullable ByteBuf delimiter, boolean flush
    ) {
        if (isSingleWholeBuffer(aggregated, offsets, delimiter)) {
            writeSingleDirect(ctx, aggregated, flush);
            return;
        }
        try {
            writeSlicesToContext(ctx, channel, aggregated, offsets, delimiter, flush);
        } finally {
            PreEncodedPacket.safeReleaseIfRetained(aggregated);
        }
    }

    private static void writeBorrowedToContext(
            ChannelHandlerContext ctx, Channel channel, ByteBuf borrowed,
            int[] offsets, @Nullable ByteBuf delimiter, boolean flush
    ) {
        if (isSingleWholeBuffer(borrowed, offsets, delimiter)) {
            writeSingleDirect(ctx, borrowed.retainedDuplicate(), flush);
            return;
        }
        writeSlicesToContext(ctx, channel, borrowed, offsets, delimiter, flush);
    }

    private static boolean isSingleWholeBuffer(ByteBuf buf, int[] offsets, @Nullable ByteBuf delimiter) {
        return offsets.length == 2 && delimiter == null && offsets[0] == 0 && offsets[1] == buf.readableBytes();
    }

    private static void writeSlicesToContext(
            ChannelHandlerContext ctx, Channel channel, ByteBuf aggregated,
            int[] offsets, @Nullable ByteBuf delimiter, boolean flush
    ) {
        int count = offsets.length - 1;
        boolean bundled = delimiter != null;
        boolean openedBundle = false;
        try {
            var promise = ctx.voidPromise();
            if (bundled) {
                ctx.write(delimiter.retainedDuplicate(), promise);
                openedBundle = true;
            }
            for (int i = 0; i < count; i++) {
                writeSliceFrame(ctx, aggregated, offsets[i], offsets[i + 1] - offsets[i], promise);
            }
            if (bundled) {
                ctx.write(delimiter.retainedDuplicate(), promise);
                openedBundle = false;
            }
            if (flush) ctx.flush();
        } catch (Throwable failure) {
            if (openedBundle) closeOpenedBundle(ctx, channel, delimiter);
            throw failure;
        }
    }

    private static void writeSingleDirect(ChannelHandlerContext ctx, ByteBuf buf, boolean flush) {
        boolean handedOff = false;
        try {
            if (flush) ctx.writeAndFlush(buf, ctx.voidPromise());
            else ctx.write(buf, ctx.voidPromise());
            handedOff = true;
        } finally {
            if (!handedOff) PreEncodedPacket.safeReleaseIfRetained(buf);
        }
    }

    private static void writeSliceFrame(
            ChannelHandlerContext ctx, ByteBuf aggregated, int start, int len, io.netty.channel.ChannelPromise promise
    ) {
        ByteBuf slice = aggregated.retainedSlice(start, len);
        boolean handedOff = false;
        try {
            ctx.write(slice, promise);
            handedOff = true;
        } finally {
            if (!handedOff) PreEncodedPacket.safeReleaseIfRetained(slice);
        }
    }

    private static void closeOpenedBundle(ChannelHandlerContext ctx, Channel channel, ByteBuf delimiter) {
        try {
            ctx.writeAndFlush(delimiter.retainedDuplicate(), ctx.voidPromise());
        } catch (Throwable closeFail) {
            channel.close();
            if (closeFail instanceof Error err) throw err;
        }
    }

    /** Package-private test seam writing this frame directly to an EmbeddedChannel encoder context. */
    void writeToContextForTest(ChannelHandlerContext ctx, Channel channel) {
        writeAggregatedToContext(ctx, channel, payload.retainedDuplicate(), offsets, delimiter, true);
    }

    private boolean tryAcquire() {
        while (true) {
            int cur = activeRefs.get();
            if (cur <= 0) return false;
            if (activeRefs.compareAndSet(cur, cur + 1)) return true;
        }
    }

    private void releaseRef() {
        if (activeRefs.decrementAndGet() == 0) {
            ReferenceCountUtil.safeRelease(payload);
        }
    }
}
