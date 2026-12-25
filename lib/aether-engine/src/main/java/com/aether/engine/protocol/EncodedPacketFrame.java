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

import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Single-allocation aggregated {@link ByteBuf} frame storing 1..N encoded Play packets via an offset table.
 * Replaces N per-packet pool allocations and T per-viewer {@code ByteBuf[]} arrays with 1 pooled buffer
 * and 1 {@code retainedDuplicate()} per viewer, slicing each frame inline on the viewer's Netty EventLoop.
 */
@ThreadSafe
final class EncodedPacketFrame implements CompiledPacketFrame {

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

    boolean writeToAll(List<Connection> targets, PreEncodedPacket.@Nullable FrameBatch frame) {
        if (!tryAcquire()) return false;
        try {
            boolean flushNow = (frame == null);
            for (int i = 0, n = targets.size(); i < n; i++) {
                dispatchToViewer(targets.get(i), flushNow, frame);
            }
            return true;
        } finally {
            releaseRef();
        }
    }

    private void dispatchToViewer(Connection conn, boolean flushNow, PreEncodedPacket.@Nullable FrameBatch frame) {
        Channel channel = conn.channel;
        ByteBuf retained = payload.retainedDuplicate();
        EventLoop loop = channel.eventLoop();
        if (loop.inEventLoop()) {
            writeAggregatedOnLoop(channel, retained, offsets, delimiter, flushNow);
        } else {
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
                return;
            } catch (Throwable failure) {
                PreEncodedPacket.safeReleaseIfRetained(retained);
                throw failure;
            }
        }
        if (frame != null) frame.markDirty(conn);
    }

    private static void writeAggregatedOnLoop(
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

    /**
     * Package-private seam writing slices of {@code aggregated} (consuming caller's 1 ownership ref)
     * directly past {@code HandlerNames.ENCODER} with {@code voidPromise()} and
     * atomic bundle delimiter closing on synchronous failure.
     */
    static void writeAggregatedToContext(
            ChannelHandlerContext ctx, Channel channel, ByteBuf aggregated,
            int[] offsets, @Nullable ByteBuf delimiter, boolean flush
    ) {
        int count = offsets.length - 1;
        if (count == 1 && delimiter == null && offsets[0] == 0 && offsets[1] == aggregated.readableBytes()) {
            writeSingleDirect(ctx, aggregated, flush);
            return;
        }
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
        } finally {
            PreEncodedPacket.safeReleaseIfRetained(aggregated);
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
