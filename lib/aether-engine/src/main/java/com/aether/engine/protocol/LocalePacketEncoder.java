package com.aether.engine.protocol;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.FastThreadLocal;
import io.papermc.paper.adventure.PaperAdventure;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Locale-bucketed encoder delegating directly to Paper 26.3's native
 * {@link PacketEncoder#encode} so {@code PacketEncoder.ADVENTURE_LOCALE} translations match
 * vanilla per-viewer encoding while pre-encoding once per distinct {@link Locale}.
 */
final class LocalePacketEncoder {

    private static final String HANDLER_NAME = "aether_locale_enc";

    private static final class InnerEncoder extends PacketEncoder<ClientGamePacketListener> {
        InnerEncoder(ProtocolInfo<ClientGamePacketListener> protocolInfo) {
            super(protocolInfo);
        }

        @SuppressWarnings("unchecked")
        void encodeNow(ChannelHandlerContext ctx, Packet<? super ClientGamePacketListener> packet, ByteBuf out) {
            try {
                super.encode(ctx, (Packet<ClientGamePacketListener>) packet, out);
            } catch (RuntimeException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalStateException("Failed locale-aware packet encoding for " + packet.type(), ex);
            }
        }
    }

    private static final class Carrier {
        final EmbeddedChannel channel = new EmbeddedChannel();
        final InnerEncoder encoder;
        final ChannelHandlerContext ctx;
        final Packet<? super ClientGamePacketListener> resetPacket;
        final ByteBuf resetScratch = Unpooled.wrappedBuffer(new byte[16]).clear();

        Carrier(ProtocolInfo<ClientGamePacketListener> protocolInfo, Packet<? super ClientGamePacketListener> resetPacket) {
            this.encoder = new InnerEncoder(protocolInfo);
            this.resetPacket = resetPacket;
            this.channel.pipeline().addLast(HANDLER_NAME, this.encoder);
            this.ctx = Objects.requireNonNull(this.channel.pipeline().context(HANDLER_NAME));
        }

        void bindLocale(@Nullable Locale locale) {
            channel.attr(PaperAdventure.LOCALE_ATTRIBUTE).set(locale);
        }

        void encode(Packet<? super ClientGamePacketListener> packet, ByteBuf out) {
            encoder.encodeNow(ctx, packet, out);
        }

        /** Resets Paper's thread-local {@code PacketEncoder.ADVENTURE_LOCALE} back to {@code null}. */
        void clearThreadLocale() {
            channel.attr(PaperAdventure.LOCALE_ATTRIBUTE).set(null);
            resetScratch.clear();
            encoder.encodeNow(ctx, resetPacket, resetScratch);
            resetScratch.clear();
        }
    }

    private final ProtocolInfo<ClientGamePacketListener> protocolInfo;
    private final Packet<? super ClientGamePacketListener> resetPacket;
    private final FastThreadLocal<Carrier> localCarrier = new FastThreadLocal<>() {
        @Override
        protected Carrier initialValue() {
            return new Carrier(protocolInfo, resetPacket);
        }
    };

    LocalePacketEncoder(ProtocolInfo<ClientGamePacketListener> protocolInfo) {
        this.protocolInfo = Objects.requireNonNull(protocolInfo, "protocolInfo");
        this.resetPacket = PreEncodedPacket.resolveBundleDelimiter(protocolInfo);
    }

    /** Fans out one localized packet by distinct viewer {@link Locale} (zero Map allocation when uniform). */
    boolean fanOutSingle(
            List<Connection> targets,
            Packet<? super ClientGamePacketListener> packet,
            PreEncodedPacket.@Nullable FrameBatch frame,
            Consumer<Connection> soleFallback
    ) {
        if (packet.isTerminal()) return false;
        return fanOutByLocale(targets, soleFallback, (locale, bucket) -> {
            EncodedPacketFrame encoded = encodeSingleForLocale(locale, packet);
            try {
                encoded.writeToAll(bucket, frame);
            } finally {
                encoded.close();
            }
        });
    }

    /** Fans out a localized packet list (bundled or plain) by distinct viewer {@link Locale}. */
    boolean fanOutList(
            List<Connection> targets,
            List<Packet<? super ClientGamePacketListener>> packets,
            @Nullable ByteBuf delimiter,
            PreEncodedPacket.@Nullable FrameBatch frame,
            Consumer<Connection> soleFallback
    ) {
        for (int i = 0, n = packets.size(); i < n; i++) {
            if (packets.get(i).isTerminal()) return false;
        }
        return fanOutByLocale(targets, soleFallback, (locale, bucket) -> {
            EncodedPacketFrame encoded = encodeListForLocale(locale, packets, delimiter);
            try {
                encoded.writeToAll(bucket, frame);
            } finally {
                encoded.close();
            }
        });
    }

    @FunctionalInterface
    private interface BucketEmitter {
        void emit(@Nullable Locale locale, List<Connection> bucket);
    }

    private boolean fanOutByLocale(
            List<Connection> targets,
            Consumer<Connection> soleFallback,
            BucketEmitter emitter
    ) {
        int readyCount = 0;
        Connection sole = null;
        Locale firstLocale = null;
        boolean uniform = true;
        for (int i = 0, n = targets.size(); i < n; i++) {
            Connection conn = targets.get(i);
            if (!PreEncodedPacket.isPlayReady(conn)) continue;
            Locale loc = localeOf(conn);
            if (readyCount == 0) {
                sole = conn;
                firstLocale = loc;
            } else if (uniform && !Objects.equals(firstLocale, loc)) {
                uniform = false;
            }
            readyCount++;
        }
        if (readyCount == 0) return true;
        if (readyCount == 1) {
            soleFallback.accept(Objects.requireNonNull(sole));
            return true;
        }
        if (uniform) {
            emitter.emit(firstLocale, targets);
            return true;
        }
        dispatchGrouped(targets, soleFallback, emitter);
        return true;
    }

    private static void dispatchGrouped(
            List<Connection> targets, Consumer<Connection> soleFallback, BucketEmitter emitter
    ) {
        for (Map.Entry<@Nullable Locale, List<Connection>> entry : groupByLocale(targets).entrySet()) {
            List<Connection> bucket = entry.getValue();
            if (bucket.size() == 1) soleFallback.accept(bucket.get(0));
            else emitter.emit(entry.getKey(), bucket);
        }
    }

    /** Package-private helper exposed for deterministic unit tests verifying locale-grouping behavior. */
    static Map<@Nullable Locale, List<Connection>> groupByLocale(List<Connection> targets) {
        Map<@Nullable Locale, List<Connection>> buckets = new HashMap<>(4);
        for (int i = 0, n = targets.size(); i < n; i++) {
            Connection conn = targets.get(i);
            if (!PreEncodedPacket.isPlayReady(conn)) continue;
            buckets.computeIfAbsent(localeOf(conn), ignored -> new ArrayList<>(4)).add(conn);
        }
        return buckets;
    }

    EncodedPacketFrame encodeSingleForLocale(@Nullable Locale locale, Packet<? super ClientGamePacketListener> packet) {
        Carrier c = localCarrier.get();
        c.bindLocale(locale);
        try {
            return EncodedPacketFrame.encodeSingle((buf, pkt) -> c.encode(pkt, buf), packet);
        } finally {
            c.clearThreadLocale();
        }
    }

    EncodedPacketFrame encodeListForLocale(
            @Nullable Locale locale,
            List<Packet<? super ClientGamePacketListener>> packets,
            @Nullable ByteBuf delimiter
    ) {
        Carrier c = localCarrier.get();
        c.bindLocale(locale);
        try {
            return EncodedPacketFrame.encodeList((buf, pkt) -> c.encode(pkt, buf), packets, delimiter);
        } finally {
            c.clearThreadLocale();
        }
    }

    private static @Nullable Locale localeOf(Connection conn) {
        return conn.channel != null ? conn.channel.attr(PaperAdventure.LOCALE_ATTRIBUTE).get() : null;
    }
}
