package com.aether.engine.protocol;

import com.aether.engine.internal.CompiledPacketFrame;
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
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Package-private pooled pre-encoding coordinator and atomic Netty EventLoop writer for high-fan-out
 * Play packets (virtual scenes, particles, world edits). Uses single-buffer {@link EncodedPacketFrame}
 * slicing for multi-viewer broadcasts, 1-task EventLoop batching for single-viewer bursts, and
 * {@link LocalePacketEncoder} bucketing for localized Adventure components.
 */
final class PreEncodedPacket {

    private static final AttributeKey<@Nullable ChannelHandlerContext> ENCODER_CTX_KEY =
            AttributeKey.valueOf("aether_play_encoder_ctx");

    private volatile @Nullable ProtocolInfo<ClientGamePacketListener> cachedProtocol;
    private volatile @Nullable LocalePacketEncoder cachedLocaleEncoder;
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

    /** Writes a non-bundled multi-packet list to one viewer in a single Netty EventLoop task. */
    void writePacketBatch(Connection conn, List<Packet<? super ClientGamePacketListener>> packets, @Nullable FrameBatch frame) {
        int size = packets.size();
        if (size == 0 || !isPlayReady(conn)) return;
        if (size == 1) { writePlayPacket(conn, packets.get(0), frame); return; }
        Channel channel = conn.channel;
        boolean flushNow = (frame == null);
        EventLoop loop = channel.eventLoop();
        if (loop.inEventLoop()) {
            writeObjectBatchInline(conn, channel, packets, flushNow);
        } else {
            List<Packet<? super ClientGamePacketListener>> snapshot = List.copyOf(packets);
            try { loop.execute(() -> writeObjectBatchInline(conn, channel, snapshot, flushNow)); }
            catch (Throwable rejected) { if (rejected instanceof Error err) throw err; return; }
        }
        if (frame != null) frame.markDirty(conn);
    }

    @Nullable ProtocolInfo<ClientGamePacketListener> playOutboundProtocol() {
        ProtocolInfo<ClientGamePacketListener> proto = cachedProtocol;
        if (proto != null) return proto;
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null) return null;
        RegistryAccess registries = server.registryAccess();
        proto = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries));
        this.cachedProtocol = proto;
        return proto;
    }

    @Nullable StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> playOutboundCodec() {
        ProtocolInfo<ClientGamePacketListener> proto = playOutboundProtocol();
        return proto != null ? proto.codec() : null;
    }

    private @Nullable LocalePacketEncoder localeEncoder() {
        LocalePacketEncoder encoder = cachedLocaleEncoder;
        if (encoder != null) return encoder;
        ProtocolInfo<ClientGamePacketListener> proto = playOutboundProtocol();
        if (proto == null) return null;
        encoder = new LocalePacketEncoder(proto);
        this.cachedLocaleEncoder = encoder;
        return encoder;
    }

    /** Pre-encodes a locale-independent packet once into a reusable frame handle. */
    @Nullable CompiledPacketFrame preEncodePacket(Packet<? super ClientGamePacketListener> packet) {
        StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> codec = playOutboundCodec();
        return codec != null ? EncodedPacketFrame.encodeSingle(codec::encode, packet) : null;
    }

    /** Pre-encodes a locale-independent packet batch once into a single pooled aggregated frame handle. */
    @Nullable CompiledPacketFrame preEncodeBatch(List<Packet<? super ClientGamePacketListener>> packets, boolean bundled) {
        if (packets.isEmpty()) return null;
        if (bundled && packets.size() > PacketTransport.MAX_BUNDLE_PACKETS) {
            throw new IllegalArgumentException("Bundled pre-encoded frame exceeds 4,096 packets: " + packets.size());
        }
        ProtocolInfo<ClientGamePacketListener> proto = playOutboundProtocol();
        if (proto == null) return null;
        ByteBuf delimiter = bundled ? bundleDelimiterBuffer(proto) : null;
        return EncodedPacketFrame.encodeList(proto.codec()::encode, packets, delimiter);
    }

    boolean broadcastCompiled(List<Connection> targets, CompiledPacketFrame compiled, @Nullable FrameBatch frame) {
        if (!(compiled instanceof EncodedPacketFrame encoded)) return false;
        return !hasAnyPlayReady(targets) || encoded.writeToAll(targets, frame);
    }

    /** Pre-encodes a locale-independent Play packet once into a pooled buffer and fans out retained slices. */
    boolean fanOutSingle(List<Connection> targets, Packet<? super ClientGamePacketListener> packet, @Nullable FrameBatch frame) {
        if (!hasAnyPlayReady(targets)) return true;
        StreamCodec<ByteBuf, Packet<? super ClientGamePacketListener>> codec = playOutboundCodec();
        if (codec == null) return false;
        EncodedPacketFrame encoded = EncodedPacketFrame.encodeSingle(codec::encode, packet);
        try {
            return encoded.writeToAll(targets, frame);
        } finally {
            encoded.close();
        }
    }

    /** Pre-encodes a non-bundled list once into 1 aggregated buffer and dispatches 1 EventLoop task per viewer. */
    boolean fanOutPacketBatch(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets, @Nullable FrameBatch frame) {
        return fanOutList(targets, packets, false, frame);
    }

    /** Pre-encodes a bundle slice once into 1 aggregated buffer and dispatches 1 atomic EventLoop task per viewer. */
    boolean fanOutBundleSlice(List<Connection> targets, List<Packet<? super ClientGamePacketListener>> slice, @Nullable FrameBatch frame) {
        return fanOutList(targets, slice, true, frame);
    }

    /** Locale-bucketed pre-encoded fan-out for a single localized Play packet. */
    boolean fanOutLocalizedSingle(
            List<Connection> targets, Packet<? super ClientGamePacketListener> packet,
            @Nullable FrameBatch frame, Consumer<Connection> soleFallback
    ) {
        LocalePacketEncoder encoder = localeEncoder();
        return encoder != null && encoder.fanOutSingle(targets, packet, frame, soleFallback);
    }

    /** Locale-bucketed pre-encoded fan-out for a localized bundle slice ({@code <= 4,096} packets). */
    boolean fanOutLocalizedBundleSlice(
            List<Connection> targets, List<Packet<? super ClientGamePacketListener>> slice,
            @Nullable FrameBatch frame, Consumer<Connection> soleFallback
    ) {
        LocalePacketEncoder encoder = localeEncoder();
        ProtocolInfo<ClientGamePacketListener> proto = playOutboundProtocol();
        if (encoder == null || proto == null) return false;
        return encoder.fanOutList(targets, slice, bundleDelimiterBuffer(proto), frame, soleFallback);
    }

    private boolean fanOutList(
            List<Connection> targets, List<Packet<? super ClientGamePacketListener>> packets,
            boolean bundled, @Nullable FrameBatch frame
    ) {
        if (packets.isEmpty() || !hasAnyPlayReady(targets)) return true;
        ProtocolInfo<ClientGamePacketListener> proto = playOutboundProtocol();
        if (proto == null) return false;
        ByteBuf delimiter = bundled ? bundleDelimiterBuffer(proto) : null;
        EncodedPacketFrame encoded = EncodedPacketFrame.encodeList(proto.codec()::encode, packets, delimiter);
        try {
            return encoded.writeToAll(targets, frame);
        } finally {
            encoded.close();
        }
    }

    /** Extracts the protocol-registered singleton delimiter required by MC 26.3's {@code StreamCodec.unit}. */
    @SuppressWarnings("unchecked")
    static Packet<? super ClientGamePacketListener> resolveBundleDelimiter(ProtocolInfo<ClientGamePacketListener> proto) {
        Packet<?>[] holder = new Packet<?>[1];
        proto.bundlerInfo().unbundlePacket(new ClientboundBundlePacket(List.of()), pkt -> {
            if (holder[0] == null) holder[0] = pkt;
        });
        return (Packet<? super ClientGamePacketListener>) Objects.requireNonNull(holder[0], "bundle delimiter");
    }

    private ByteBuf bundleDelimiterBuffer(ProtocolInfo<ClientGamePacketListener> proto) {
        ByteBuf cached = cachedDelimiter;
        if (cached != null) return cached;
        ByteBuf tmp = PooledByteBufAllocator.DEFAULT.buffer(8, 16);
        try {
            proto.codec().encode(tmp, resolveBundleDelimiter(proto));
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
        for (int i = 0, n = targets.size(); i < n; i++) if (isPlayReady(targets.get(i))) return true;
        return false;
    }

    private static void writeObjectInline(Connection conn, Channel channel, Packet<?> packet, boolean flush) {
        if (!isPlayReady(conn)) return;
        if (flush) channel.writeAndFlush(packet, channel.voidPromise()); else channel.write(packet, channel.voidPromise());
    }

    private static void writeObjectBatchInline(
            Connection conn, Channel channel, List<Packet<? super ClientGamePacketListener>> packets, boolean flush
    ) {
        if (!isPlayReady(conn)) return;
        writeObjectsToChannel(channel, packets, flush);
    }

    static void writeObjectsToChannel(Channel channel, List<Packet<? super ClientGamePacketListener>> packets, boolean flush) {
        var promise = channel.voidPromise();
        for (int i = 0, n = packets.size(); i < n; i++) channel.write(packets.get(i), promise);
        if (flush) channel.flush();
    }

    static @Nullable ChannelHandlerContext playEncoderContext(Connection conn, Channel channel) {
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

    static void safeReleaseIfRetained(@Nullable ByteBuf buf) {
        if (buf != null && buf.refCnt() > 0) ReferenceCountUtil.safeRelease(buf);
    }

    /** Lightweight coalescing flush tracker owned by {@link PacketTransport}. */
    interface FrameBatch { void markDirty(Connection connection); }
}
