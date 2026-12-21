package com.aether.engine.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoop;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.PacketListener;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundleDelimiterPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Package-private pooled pre-encoded {@link ByteBuf} and atomic EventLoop writer for locale-independent
 * high-fan-out Play packets (virtual entities, holograms, particles, chunk updates).
 * <p>
 * All writes (single or bundled) run atomically on the connection's Netty {@link EventLoop} after verifying
 * {@link ConnectionProtocol#PLAY}, preventing bundle interleaving, configuration-phase packet ID corruption,
 * and out-of-order delivery against Paper's {@code pendingActions} queue.
 */
final class PreEncodedPacket {

    private static final ClientboundBundleDelimiterPacket BUNDLE_DELIMITER = new ClientboundBundleDelimiterPacket();
    private static final AttributeKey<@Nullable ChannelHandlerContext> ENCODER_CTX_KEY =
            AttributeKey.valueOf("aether_play_encoder_ctx");

    private volatile @Nullable StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> cachedCodec;
    private volatile @Nullable ByteBuf cachedDelimiter;

    static boolean isPlayReady(@Nullable Connection conn) {
        if (conn == null || conn.isPending || !conn.isConnected()) return false;
        PacketListener listener = conn.getPacketListener();
        if (listener == null || listener.protocol() != ConnectionProtocol.PLAY) return false;
        Channel channel = conn.channel;
        return channel != null && channel.isActive();
    }

    /** Writes a single Play packet directly on the connection's Netty EventLoop (same FIFO as broadcasts). */
    void writePlayPacket(Connection conn, Packet<?> packet, @Nullable FrameBatch frame) {
        if (!isPlayReady(conn)) return;
        Channel channel = conn.channel;
        boolean flushNow = (frame == null);
        EventLoop loop = channel.eventLoop();
        if (loop.inEventLoop()) writeObjectInline(conn, channel, packet, flushNow);
        else {
            try { loop.execute(() -> writeObjectInline(conn, channel, packet, flushNow)); }
            catch (Throwable rejected) { if (rejected instanceof Error err) throw err; return; }
        }
        if (frame != null) frame.markDirty(conn);
    }

    @Nullable StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> playOutboundCodec() {
        StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> codec = cachedCodec;
        if (codec != null) return codec;
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null) return null;
        RegistryAccess registries = server.registryAccess();
        codec = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries)).codec();
        this.cachedCodec = codec;
        return codec;
    }

    /** Pre-encodes a locale-independent Play packet once into a pooled buffer and fans out zero-copy slices. */
    boolean fanOutSingle(
            List<Connection> targets,
            Packet<? super ClientGamePacketListener> packet,
            @Nullable FrameBatch frame
    ) {
        if (!hasAnyPlayReady(targets)) return true;
        StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> codec = playOutboundCodec();
        if (codec == null) return false;
        ByteBuf encoded = PooledByteBufAllocator.DEFAULT.ioBuffer(128);
        try {
            codec.encode(encoded, packet);
            writeBufferToAll(targets, encoded, frame);
            return true;
        } finally {
            ReferenceCountUtil.safeRelease(encoded);
        }
    }

    /** Pre-encodes a non-bundled list of packets once and dispatches 1 EventLoop task per viewer (e.g. particle shapes). */
    boolean fanOutPacketBatch(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets, @Nullable FrameBatch frame) {
        return fanOutList(targets, packets, false, frame);
    }

    /** Pre-encodes a bundle slice once into pooled buffers and dispatches 1 atomic Netty EventLoop task per viewer. */
    boolean fanOutBundleSlice(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> slice, @Nullable FrameBatch frame) {
        return fanOutList(targets, slice, true, frame);
    }

    private boolean fanOutList(
            List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets,
            boolean bundled, @Nullable FrameBatch frame
    ) {
        if (packets.isEmpty() || !hasAnyPlayReady(targets)) return true;
        StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> codec = playOutboundCodec();
        if (codec == null) return false;
        ByteBuf delimiter = bundled ? bundleDelimiterBuffer(codec) : null;
        ByteBuf[] encoded = new ByteBuf[packets.size()];
        try {
            for (int i = 0; i < packets.size(); i++) {
                ByteBuf buf = PooledByteBufAllocator.DEFAULT.ioBuffer(96);
                codec.encode(buf, packets.get(i));
                encoded[i] = buf;
            }
            writeFramesToAll(targets, delimiter, encoded, frame);
            return true;
        } finally {
            releaseAll(encoded, 0);
        }
    }

    private ByteBuf bundleDelimiterBuffer(StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> codec) {
        ByteBuf cached = cachedDelimiter;
        if (cached != null) return cached;
        ByteBuf tmp = PooledByteBufAllocator.DEFAULT.buffer(8, 16);
        try {
            codec.encode(tmp, BUNDLE_DELIMITER);
            byte[] bytes = new byte[tmp.readableBytes()];
            tmp.readBytes(bytes);
            cached = Unpooled.unreleasableBuffer(Unpooled.wrappedBuffer(bytes)).asReadOnly();
            this.cachedDelimiter = cached;
            return cached;
        } finally {
            ReferenceCountUtil.safeRelease(tmp);
        }
    }

    private static boolean hasAnyPlayReady(List<Connection> targets) {
        for (int i = 0, n = targets.size(); i < n; i++) {
            if (isPlayReady(targets.get(i))) return true;
        }
        return false;
    }

    private static void writeBufferToAll(List<Connection> targets, ByteBuf encoded, @Nullable FrameBatch frame) {
        boolean flushNow = (frame == null);
        for (int i = 0, n = targets.size(); i < n; i++) {
            Connection conn = targets.get(i);
            if (!isPlayReady(conn)) continue;
            Channel channel = conn.channel;
            ByteBuf slice = encoded.retainedDuplicate();
            EventLoop loop = channel.eventLoop();
            if (loop.inEventLoop()) {
                writeSliceInline(conn, channel, slice, flushNow);
            } else {
                try { loop.execute(() -> writeSliceInline(conn, channel, slice, flushNow)); }
                catch (Throwable rejected) {
                    ReferenceCountUtil.safeRelease(slice);
                    if (rejected instanceof Error err) throw err;
                }
            }
            if (frame != null) frame.markDirty(conn);
        }
    }

    private static void writeFramesToAll(
            List<Connection> targets, @Nullable ByteBuf delimiter, ByteBuf[] encodedPackets, @Nullable FrameBatch frame
    ) {
        boolean flushNow = (frame == null);
        boolean bundled = delimiter != null;
        for (int t = 0, n = targets.size(); t < n; t++) {
            Connection conn = targets.get(t);
            if (!isPlayReady(conn)) continue;
            Channel channel = conn.channel;
            ByteBuf[] frames = retainFrames(delimiter, encodedPackets);
            EventLoop loop = channel.eventLoop();
            if (loop.inEventLoop()) {
                writeFramesInline(conn, channel, frames, bundled, flushNow);
            } else {
                try {
                    loop.execute(() -> writeFramesInline(conn, channel, frames, bundled, flushNow));
                } catch (Throwable rejected) {
                    releaseAll(frames, 0);
                    if (rejected instanceof Error err) throw err;
                }
            }
            if (frame != null) frame.markDirty(conn);
        }
    }

    private static ByteBuf[] retainFrames(@Nullable ByteBuf delimiter, ByteBuf[] encodedPackets) {
        int payloadCount = encodedPackets.length;
        if (delimiter == null) {
            ByteBuf[] frames = new ByteBuf[payloadCount];
            for (int i = 0; i < payloadCount; i++) frames[i] = encodedPackets[i].retainedDuplicate();
            return frames;
        }
        ByteBuf[] frames = new ByteBuf[payloadCount + 2];
        frames[0] = delimiter.retainedDuplicate();
        for (int i = 0; i < payloadCount; i++) frames[i + 1] = encodedPackets[i].retainedDuplicate();
        frames[payloadCount + 1] = delimiter.retainedDuplicate();
        return frames;
    }

    private static void writeObjectInline(Connection conn, Channel channel, Packet<?> packet, boolean flush) {
        if (!isPlayReady(conn)) return;
        if (flush) channel.writeAndFlush(packet, channel.voidPromise()); else channel.write(packet, channel.voidPromise());
    }

    private static void writeSliceInline(Connection conn, Channel channel, ByteBuf slice, boolean flush) {
        ChannelHandlerContext ctx = playEncoderContext(conn, channel);
        if (ctx == null) { safeReleaseIfRetained(slice); return; }
        boolean handedOff = false;
        try {
            if (flush) ctx.writeAndFlush(slice, ctx.voidPromise()); else ctx.write(slice, ctx.voidPromise());
            handedOff = true;
        } finally {
            if (!handedOff) safeReleaseIfRetained(slice);
        }
    }

    private static void writeFramesInline(
            Connection conn, Channel channel, ByteBuf[] frames, boolean bundled, boolean flush
    ) {
        ChannelHandlerContext ctx = playEncoderContext(conn, channel);
        if (ctx == null) { releaseAll(frames, 0); return; }
        writeFramesToContext(ctx, channel, frames, bundled, flush);
    }

    static void writeFramesToContext(
            ChannelHandlerContext ctx, Channel channel, ByteBuf[] frames, boolean bundled, boolean flush
    ) {
        int written = 0;
        try {
            var promise = ctx.voidPromise();
            for (int i = 0; i < frames.length; i++) {
                ctx.write(frames[i], promise);
                written = i + 1;
            }
            if (flush) ctx.flush();
        } catch (Throwable failure) {
            closeUnfinishedBundle(ctx, channel, frames, written, bundled);
            throw failure;
        }
    }

    private static void closeUnfinishedBundle(
            ChannelHandlerContext ctx, Channel channel, ByteBuf[] frames, int written, boolean bundled
    ) {
        int lastIdx = frames.length - 1;
        if (bundled && written > 0 && written <= lastIdx) {
            releaseAll(frames, written, lastIdx);
            try {
                ctx.writeAndFlush(frames[lastIdx], ctx.voidPromise());
            } catch (Throwable closeFail) {
                safeReleaseIfRetained(frames[lastIdx]);
                channel.close();
                if (closeFail instanceof Error err) throw err;
            }
            return;
        }
        releaseAll(frames, written);
    }

    private static @Nullable ChannelHandlerContext playEncoderContext(Connection conn, Channel channel) {
        return isPlayReady(conn) ? resolveEncoderContext(channel) : null;
    }

    static @Nullable ChannelHandlerContext resolveEncoderContext(Channel channel) {
        var attr = channel.attr(ENCODER_CTX_KEY);
        ChannelHandlerContext ctx = attr.get();
        if (ctx != null && !ctx.isRemoved()) return ctx;
        ctx = channel.pipeline().context(HandlerNames.ENCODER);
        attr.set(ctx);
        return ctx;
    }

    private static void releaseAll(ByteBuf[] buffers, int fromIndex) { releaseAll(buffers, fromIndex, buffers.length); }

    private static void releaseAll(ByteBuf[] buffers, int fromIndex, int toExclusive) {
        for (int i = fromIndex; i < toExclusive; i++) safeReleaseIfRetained(buffers[i]);
    }

    private static void safeReleaseIfRetained(@Nullable ByteBuf buf) {
        if (buf != null && buf.refCnt() > 0) ReferenceCountUtil.safeRelease(buf);
    }

    /** Lightweight coalescing flush tracker owned by {@link PacketTransport}. */
    interface FrameBatch {
        void markDirty(Connection connection);
    }
}
