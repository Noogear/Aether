package com.aether.engine.protocol;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.session.SessionRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import io.papermc.paper.adventure.PaperAdventure;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.translation.GlobalTranslator;
import net.kyori.adventure.translation.TranslationStore;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.server.Bootstrap;
import org.bukkit.craftbukkit.CraftRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies single-buffer aggregated {@link EncodedPacketFrame} slicing, bundle error recovery,
 * lock-free close safety, {@link LocalePacketEncoder} thread-local hygiene, and scratch reuse.
 */
final class ProtocolOptimizationTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        if (CraftRegistry.getMinecraftRegistry() == null) {
            CraftRegistry.setMinecraftRegistry(RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        }
    }

    @Test
    void aggregatedFrameWritesAllSlicesWithVoidPromiseAndZeroByteBufLeak() {
        AtomicInteger voidPromises = new AtomicInteger();
        EmbeddedChannel ch = createChannelWithEncoder(voidPromises, -1);
        ChannelHandlerContext ctx = PreEncodedPacket.resolveEncoderContext(ch);

        ByteBuf agg = UnpooledByteBufAllocator.DEFAULT.buffer(32);
        int o0 = agg.writerIndex();
        agg.writeInt(0x11111111);
        int o1 = agg.writerIndex();
        agg.writeLong(0x2222222233333333L);
        int o2 = agg.writerIndex();
        agg.writeShort(0x4444);
        int o3 = agg.writerIndex();
        int[] offsets = {o0, o1, o2, o3};

        // Non-bundled 3-frame batch
        EncodedPacketFrame.writeAggregatedToContext(ctx, ch, agg.retainedDuplicate(), offsets, null, true);
        assertEquals(3, voidPromises.get());
        assertEquals(3, ch.outboundMessages().size());
        ByteBuf m0 = ch.readOutbound();
        ByteBuf m1 = ch.readOutbound();
        ByteBuf m2 = ch.readOutbound();
        assertEquals(0x11111111, m0.readInt());
        assertEquals(0x2222222233333333L, m1.readLong());
        assertEquals((short) 0x4444, m2.readShort());
        ReferenceCountUtil.safeRelease(m0);
        ReferenceCountUtil.safeRelease(m1);
        ReferenceCountUtil.safeRelease(m2);
        assertEquals(1, agg.refCnt());

        // Bundled 3-frame batch wraps opening and closing delimiters
        ByteBuf delim = Unpooled.unreleasableBuffer(Unpooled.wrappedBuffer(new byte[]{0x7F})).asReadOnly();
        voidPromises.set(0);
        EncodedPacketFrame.writeAggregatedToContext(ctx, ch, agg.retainedDuplicate(), offsets, delim, true);
        assertEquals(5, voidPromises.get());
        assertEquals(5, ch.outboundMessages().size());
        ByteBuf dOpen = ch.readOutbound();
        assertEquals((byte) 0x7F, dOpen.readByte());
        ReferenceCountUtil.safeRelease(dOpen);
        for (int i = 0; i < 3; i++) ReferenceCountUtil.safeRelease(ch.readOutbound());
        ByteBuf dClose = ch.readOutbound();
        assertEquals((byte) 0x7F, dClose.readByte());
        ReferenceCountUtil.safeRelease(dClose);

        // Single-packet fast path hands off buffer directly without extra slice
        ByteBuf single = UnpooledByteBufAllocator.DEFAULT.buffer(8).writeInt(999);
        EncodedPacketFrame.writeAggregatedToContext(ctx, ch, single, new int[]{0, 4}, null, true);
        ByteBuf outSingle = ch.readOutbound();
        assertEquals(999, outSingle.readInt());
        ReferenceCountUtil.safeRelease(outSingle);
        assertEquals(0, single.refCnt());

        agg.release();
        assertEquals(0, agg.refCnt());
        ch.finishAndReleaseAll();
    }

    @Test
    void aggregatedFrameClosesBundleAndReleasesAllRefsOnMidWriteFailure() {
        AtomicInteger voidPromises = new AtomicInteger();
        EmbeddedChannel ch = createChannelWithEncoder(voidPromises, -1);
        ChannelHandlerContext ctx = PreEncodedPacket.resolveEncoderContext(ch);

        ByteBuf agg = UnpooledByteBufAllocator.DEFAULT.buffer(16);
        agg.writeInt(10).writeInt(20).writeInt(30);
        // Frame 0 [0, 4) succeeds; frame 1 [4, 999) triggers synchronous IndexOutOfBoundsException
        int[] malformedOffsets = {0, 4, 999, 12};
        ByteBuf delim = Unpooled.unreleasableBuffer(Unpooled.wrappedBuffer(new byte[]{0x55})).asReadOnly();

        assertThrows(IndexOutOfBoundsException.class, () ->
                EncodedPacketFrame.writeAggregatedToContext(ctx, ch, agg.retainedDuplicate(), malformedOffsets, delim, true));

        // Outbound must contain: opening delimiter, slice 0, closing delimiter (3 frames)
        assertEquals(3, ch.outboundMessages().size());
        ByteBuf f0 = ch.readOutbound();
        ByteBuf f1 = ch.readOutbound();
        ByteBuf f2 = ch.readOutbound();
        assertEquals((byte) 0x55, f0.readByte());
        assertEquals(10, f1.readInt());
        assertEquals((byte) 0x55, f2.readByte());
        ReferenceCountUtil.safeRelease(f0);
        ReferenceCountUtil.safeRelease(f1);
        ReferenceCountUtil.safeRelease(f2);

        // Underlying aggregated buffer must have zero leaked references
        assertEquals(1, agg.refCnt());
        agg.release();
        assertEquals(0, agg.refCnt());
        ch.finishAndReleaseAll();
    }

    @Test
    void compiledFrameLifecycleCloseIsIdempotentAndReleasesUnderlyingPoolBuffer() {
        ByteBuf backing = UnpooledByteBufAllocator.DEFAULT.buffer(8).writeInt(42);
        EncodedPacketFrame frame = new EncodedPacketFrame(backing, new int[]{0, 4}, null);
        assertEquals(1, frame.packetCount());
        assertFalse(frame.isBundled());
        assertFalse(frame.isClosed());
        assertTrue(frame.writeToAll(List.of(), null));

        frame.close();
        frame.close(); // idempotent
        assertTrue(frame.isClosed());
        assertEquals(0, backing.refCnt());
        assertFalse(frame.writeToAll(List.of(), null));
    }

    @Test
    void localePacketEncoderEncodesBatchAndClearsThreadLocalAdventureLocale() {
        RegistryAccess registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        ProtocolInfo<ClientGamePacketListener> protocol =
                GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries));
        LocalePacketEncoder encoder = new LocalePacketEncoder(protocol);

        // Verify MC 26.3 singleton bundle delimiter encodes cleanly without StreamCodec.unit mismatch
        ByteBuf delimOut = Unpooled.buffer(8);
        try {
            protocol.codec().encode(delimOut, PreEncodedPacket.resolveBundleDelimiter(protocol));
            assertTrue(delimOut.readableBytes() > 0);
        } finally {
            delimOut.release();
        }

        Packet<? super ClientGamePacketListener> p1 = new ClientboundSetTitlesAnimationPacket(5, 20, 5);
        Packet<? super ClientGamePacketListener> p2 = new ClientboundSetTitlesAnimationPacket(10, 40, 10);

        EncodedPacketFrame single = encoder.encodeSingleForLocale(Locale.SIMPLIFIED_CHINESE, p1);
        try {
            assertEquals(1, single.packetCount());
            // ThreadLocal PacketEncoder.ADVENTURE_LOCALE must be cleanly reset to null
            FriendlyByteBuf probe = new FriendlyByteBuf(Unpooled.buffer(4));
            assertNull(probe.adventure$locale);
            probe.release();
        } finally {
            single.close();
        }

        EncodedPacketFrame batch = encoder.encodeListForLocale(Locale.US, List.of(p1, p2), null);
        try {
            assertEquals(2, batch.packetCount());
            FriendlyByteBuf probe = new FriendlyByteBuf(Unpooled.buffer(4));
            assertNull(probe.adventure$locale);
            probe.release();
        } finally {
            batch.close();
        }

        // Verify distinct Adventure translations produce genuinely localized wire payloads per Locale bucket
        var store = TranslationStore.messageFormat(Key.key("aether", "test_locale_encoder"));
        store.register("aether.test.hello", Locale.US, new java.text.MessageFormat("Hello World", Locale.US));
        store.register("aether.test.hello", Locale.SIMPLIFIED_CHINESE, new java.text.MessageFormat("你好世界", Locale.SIMPLIFIED_CHINESE));
        GlobalTranslator.translator().addSource(store);
        try {
            Packet<? super ClientGamePacketListener> chat = new ClientboundSystemChatPacket(
                    PaperAdventure.asVanilla(Component.translatable("aether.test.hello")), false
            );
            EncodedPacketFrame enFrame = encoder.encodeSingleForLocale(Locale.US, chat);
            EncodedPacketFrame zhFrame = encoder.encodeSingleForLocale(Locale.SIMPLIFIED_CHINESE, chat);
            EmbeddedChannel enCh = createChannelWithEncoder(new AtomicInteger(), -1);
            EmbeddedChannel zhCh = createChannelWithEncoder(new AtomicInteger(), -1);
            try {
                byte[] enBytes = captureFirstOutboundBytes(enFrame, enCh);
                byte[] zhBytes = captureFirstOutboundBytes(zhFrame, zhCh);
                assertNotEquals(java.util.Arrays.toString(enBytes), java.util.Arrays.toString(zhBytes));
                assertTrue(new String(enBytes, java.nio.charset.StandardCharsets.UTF_8).contains("Hello World"));
                assertTrue(new String(zhBytes, java.nio.charset.StandardCharsets.UTF_8).contains("你好世界"));
            } finally {
                enFrame.close();
                zhFrame.close();
                enCh.finishAndReleaseAll();
                zhCh.finishAndReleaseAll();
            }
            FriendlyByteBuf probe = new FriendlyByteBuf(Unpooled.buffer(4));
            assertNull(probe.adventure$locale);
            probe.release();
        } finally {
            GlobalTranslator.translator().removeSource(store);
        }
    }

    private static byte[] captureFirstOutboundBytes(EncodedPacketFrame frame, EmbeddedChannel ch) {
        ChannelHandlerContext ctx = PreEncodedPacket.resolveEncoderContext(ch);
        frame.writeToContextForTest(ctx, ch);
        ByteBuf out = ch.readOutbound();
        try {
            byte[] bytes = new byte[out.readableBytes()];
            out.readBytes(bytes);
            return bytes;
        } finally {
            ReferenceCountUtil.safeRelease(out);
        }
    }

    @Test
    void connectionScratchIsReusedSequentiallyIsolatedWhenNestedAndShardOffloadWorks() throws Exception {
        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, sessions)) {
            PacketTransport transport = new PacketTransport(loops, ingress);
            NativePacketAccess access = sessions.requireCapability(NativePacketAccess.class);

            List<Connection> first = access.borrowConnectionScratch();
            List<Connection> nested = access.borrowConnectionScratch();
            assertNotSame(first, nested);
            access.releaseConnectionScratch(nested);
            access.releaseConnectionScratch(first);

            List<Connection> reused = access.borrowConnectionScratch();
            assertSame(first, reused);
            access.releaseConnectionScratch(reused);

            assertFalse(access.isOnEngineShard());
            CountDownLatch latch = new CountDownLatch(1);
            AtomicInteger onShard = new AtomicInteger();
            access.executeOnShard(12345L, () -> {
                if (access.isOnEngineShard()) onShard.incrementAndGet();
                latch.countDown();
            });
            assertTrue(latch.await(3, TimeUnit.SECONDS));
            assertEquals(1, onShard.get());
        }
    }

    @Test
    void singleViewerBatchWritesAllPacketsWithSingleFlushAndVoidPromise() {
        AtomicInteger voidPromises = new AtomicInteger();
        AtomicInteger flushes = new AtomicInteger();
        EmbeddedChannel ch = new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                if (promise.isVoid()) voidPromises.incrementAndGet();
                super.write(ctx, msg, promise);
            }

            @Override
            public void flush(ChannelHandlerContext ctx) throws Exception {
                flushes.incrementAndGet();
                super.flush(ctx);
            }
        });

        List<Packet<? super ClientGamePacketListener>> batch = List.of(
                new ClientboundSetTitlesAnimationPacket(1, 2, 3),
                new ClientboundSetTitlesAnimationPacket(4, 5, 6),
                new ClientboundSetTitlesAnimationPacket(7, 8, 9)
        );
        PreEncodedPacket.writeObjectsToChannel(ch, batch, true);
        assertEquals(3, voidPromises.get());
        assertEquals(1, flushes.get());
        assertEquals(3, ch.outboundMessages().size());
        ch.finishAndReleaseAll();
    }

    private static EmbeddedChannel createChannelWithEncoder(AtomicInteger voidPromises, int failOnWriteIndex) {
        AtomicInteger writes = new AtomicInteger();
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast("downstream", new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                int idx = writes.incrementAndGet();
                if (idx == failOnWriteIndex) {
                    ReferenceCountUtil.safeRelease(msg);
                    throw new IllegalStateException("Simulated mid-bundle write failure");
                }
                if (promise.isVoid()) voidPromises.incrementAndGet();
                super.write(ctx, msg, promise);
            }
        });
        ch.pipeline().addLast(HandlerNames.ENCODER, new ChannelOutboundHandlerAdapter());
        return ch;
    }
}
