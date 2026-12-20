package com.aether.engine.protocol;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import com.aether.core.arch.BytecodeArchGuard;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.ui.MenuScreen;
import net.kyori.adventure.text.Component;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.FastThreadLocalThread;
import net.minecraft.core.BlockPos;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.Vec3;
import org.bukkit.inventory.EquipmentSlot;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@code lib:aether-engine} bytecode boundary (zero NMS leakage on public API),
 * Netty EmbeddedChannel virtual-entity routing, frame flush coalescing, 4,096 bundle chunking,
 * and non-shard FastThreadLocalThread safety.
 */
final class AetherEngineVerificationTest {

    private static final BytecodeArchGuard GUARD = BytecodeArchGuard.scanMainClassesOf(PacketTransport.class);

    @Test
    void enginePublicApiNeverLeaksNmsCraftBukkitOrMoonrise() {
        assertTrue(GUARD.classCount() >= 16);
        GUARD.assertNoPackageCycles("com.aether.engine");
        GUARD.assertAllPackagesNullMarked();
        GUARD.assertNoMutableStaticFields();
        GUARD.assertPublicApiNeverExposes(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "ca.spottedleaf.concurrentutil.",
                "net.momirealms.craftengine."
        ));
        GUARD.assertNoDependencyOn(List.of(
                "com.github.retrooper.packetevents.",
                "io.github.retrooper.packetevents.",
                "net.momirealms.sparrow.",
                "org.snakeyaml."
        ));
        GUARD.assertNoMethodCall("org.bukkit.inventory.ItemStack", "getItemMeta");
        GUARD.assertNoMethodCall("org.bukkit.Bukkit", "getScheduler");
        GUARD.assertNoMethodCall("org.bukkit.World", "getNearbyEntities");
        GUARD.assertNoMethodCall("net.minecraft.world.item.component.CustomData", "copyTag");
    }

    @Test
    void menuScreenEnforcesRowAndSlotBoundsWithoutServerBootstrap() {
        MenuScreen screen = MenuScreen.create(3, Component.text("Aether Menu"));
        assertEquals(3, screen.rows());
        assertEquals(27, screen.size());
        assertThrows(IllegalArgumentException.class, () -> MenuScreen.create(0, Component.empty()));
        assertThrows(IllegalArgumentException.class, () -> MenuScreen.create(7, Component.empty()));
        assertThrows(IndexOutOfBoundsException.class, () -> screen.slot(-1, null, null));
        assertThrows(IndexOutOfBoundsException.class, () -> screen.slot(27, null, null));
    }

    @Test
    void packedPosMatchesMojang263AndMoonriseExactly() {
        int[][] samples = {
                {0, 0, 0},
                {-1, -64, -1},
                {123456, 319, -987654},
                {-29_000_000, -2048, 29_000_000}
        };
        for (int[] s : samples) {
            assertEquals(BlockPos.asLong(s[0], s[1], s[2]), PackedPos.packBlock(s[0], s[1], s[2]));
            assertEquals(CoordinateUtils.getChunkKey(s[0] >> 4, s[2] >> 4), PackedPos.packChunk(s[0] >> 4, s[2] >> 4));
        }
    }

    @Test
    void protocolIngressInterceptsVirtualEntitiesAndPassesThroughRealEntities() throws Exception {
        UUID playerId = UUID.randomUUID();
        List<VirtualInteraction> received = new ArrayList<>();
        CountDownLatch latch = new CountDownLatch(2);
        AtomicInteger passedThrough = new AtomicInteger();

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("proto-test", 2, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolIngress ingress = new ProtocolIngress(loops)) {
            loops.startAll();
            ingress.registerEntities(new int[]{9001, 9002}, interaction -> {
                synchronized (received) {
                    received.add(interaction);
                }
                latch.countDown();
            });

            EmbeddedChannel channel = new EmbeddedChannel();
            channel.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    passedThrough.incrementAndGet();
                }
            });
            channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, "aether_protocol_ingress",
                    ingress.createInboundHandler(playerId));

            // 1. Registered virtual entity -> right-click interact (intercepted)
            channel.writeInbound(new ServerboundInteractPacket(9001, InteractionHand.OFF_HAND, Vec3.ZERO, true));
            // 2. Registered virtual entity -> left-click attack (intercepted)
            channel.writeInbound(new ServerboundAttackPacket(9002));
            // 3. Unregistered real entity -> must pass through to packet_handler
            channel.writeInbound(new ServerboundAttackPacket(42));
            channel.finishAndReleaseAll();

            assertTrue(latch.await(3, TimeUnit.SECONDS));
            assertEquals(1, passedThrough.get());
            assertEquals(2, received.size());
            assertEquals(new VirtualInteraction(playerId, 9001, VirtualInteraction.Kind.INTERACT, EquipmentSlot.OFF_HAND, true), received.get(0));
            assertEquals(new VirtualInteraction(playerId, 9002, VirtualInteraction.Kind.ATTACK, EquipmentSlot.HAND, false), received.get(1));
        }
    }

    @Test
    void packetTransportCoalescesFlushesAndChunksBundlesAbove4096() {
        RecordingSink sink1 = new RecordingSink();
        RecordingSink sink2 = new RecordingSink();

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("tx-test", 2, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolIngress ingress = new ProtocolIngress(loops)) {
            PacketTransport transport = new PacketTransport(loops, ingress);

            int flushed = transport.runInFrame(() -> {
                for (int i = 0; i < 10; i++) {
                    transport.writePacketToSink(sink1, new ClientboundSetTitlesAnimationPacket(i, 10, 5));
                }
            });
            assertEquals(1, flushed);
            assertEquals(10, sink1.packets.size());
            assertEquals(0, sink1.immediateFlushes);
            assertEquals(1, sink1.explicitFlushes);

            List<Packet<? super ClientGamePacketListener>> huge = new ArrayList<>(5000);
            for (int i = 0; i < 5000; i++) {
                huge.add(new ClientboundSetTitlesAnimationPacket(i, 10, 5));
            }
            transport.sendAtomicBundleToSink(sink2, huge);
            assertEquals(2, sink2.packets.size());
            assertEquals(1, sink2.immediateFlushes);
            assertEquals(4096, countBundleEntries(assertInstanceOf(ClientboundBundlePacket.class, sink2.packets.get(0))));
            assertEquals(904, countBundleEntries(assertInstanceOf(ClientboundBundlePacket.class, sink2.packets.get(1))));
        }
    }

    @Test
    void foreignFastThreadLocalThreadNeverLeaksIntoShardFrameBuffer() throws Exception {
        RecordingSink sink = new RecordingSink();
        AtomicReference<Throwable> error = new AtomicReference<>();

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("ftl-test", 2, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolIngress ingress = new ProtocolIngress(loops)) {
            PacketTransport transport = new PacketTransport(loops, ingress);

            FastThreadLocalThread foreignNettyThread = new FastThreadLocalThread(() -> {
                try {
                    transport.writePacketToSink(sink, new ClientboundSetTitlesAnimationPacket(1, 7, 1));
                } catch (Throwable t) {
                    error.set(t);
                }
            });
            foreignNettyThread.start();
            foreignNettyThread.join(3000);
            assertFalse(foreignNettyThread.isAlive());
            assertNull(error.get());
            assertEquals(1, sink.packets.size());
            assertEquals(1, sink.immediateFlushes);
            assertEquals(0, sink.explicitFlushes);
        }
    }

    @Test
    void protocolIngressBatchDiffAndPlayReadyGuardWorkDeterministically() {
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("diff-test", 2, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolIngress ingress = new ProtocolIngress(loops)) {
            assertFalse(PreEncodedPacket.isPlayReady(null));
            ingress.applyRouteDiff(
                    new int[]{101, 102, 103},
                    List.of(i -> {}, i -> {}, i -> {}),
                    new int[0]
            );
            assertEquals(3, ingress.registeredRouteCount());
            ingress.applyRouteDiff(
                    new int[]{104},
                    List.of(i -> {}),
                    new int[]{101, 102}
            );
            assertEquals(2, ingress.registeredRouteCount());
        }
    }

    private static int countBundleEntries(ClientboundBundlePacket bundle) {
        int count = 0;
        for (var ignored : bundle.subPackets()) {
            count++;
        }
        return count;
    }

    private static final class RecordingSink implements PacketTransport.TestSink {
        final List<Packet<?>> packets = new ArrayList<>();
        int immediateFlushes;
        int explicitFlushes;

        @Override public boolean isConnected() { return true; }

        @Override
        public void send(Packet<?> packet, boolean flush) {
            packets.add(packet);
            if (flush) immediateFlushes++;
        }

        @Override
        public void flush() {
            explicitFlushes++;
        }
    }
}
