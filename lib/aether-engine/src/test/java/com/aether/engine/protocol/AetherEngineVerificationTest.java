package com.aether.engine.protocol;

import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import com.aether.core.arch.BytecodeArchGuard;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.core.spatial.PackedPos;
import com.aether.engine.internal.ContainerClickRing;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SessionInternalAccess;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuScreen;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import net.kyori.adventure.text.Component;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.concurrent.FastThreadLocalThread;
import net.minecraft.core.BlockPos;
import net.minecraft.core.PositionAndRotation;
import net.minecraft.core.SectionPos;
import net.minecraft.network.Connection;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
        assertTrue(GUARD.classCount() >= 22);
        GUARD.assertNoPackageCycles("com.aether.engine");
        GUARD.assertNoPackageCycles("com.aether.engine.ui");
        GUARD.assertNoPackageCycles("com.aether.engine.ui.view");
        GUARD.assertNoDependencyOn("com.aether.engine.particle", List.of(
                "com.aether.engine.scene."
        ));
        GUARD.assertNoDependencyOn("com.aether.engine.ui.hud", List.of(
                "net.minecraft.", "org.bukkit.craftbukkit.", "ca.spottedleaf.moonrise.",
                "com.aether.engine.ui.menu.", "com.aether.engine.ui.view.", "com.aether.engine.ui.inventory."
        ));
        GUARD.assertNoDependencyOn("com.aether.engine.ui.inventory", List.of(
                "com.aether.engine.ui.menu.", "com.aether.engine.ui.view.", "com.aether.engine.ui.hud."
        ));
        GUARD.assertNoDependencyOn("com.aether.engine.ui.menu", List.of(
                "com.aether.engine.ui.view.", "com.aether.engine.ui.hud."
        ));
        GUARD.assertNoDependencyOn("com.aether.engine.ui.view", List.of(
                "net.minecraft.", "org.bukkit.craftbukkit.", "ca.spottedleaf.moonrise.",
                "com.aether.engine.ui.inventory."
        ));
        GUARD.assertNoDependencyOn("com.aether.engine.ui.view.core", List.of(
                "com.aether.engine.ui.view.internal.",
                "com.aether.engine.ui.view.container.", "com.aether.engine.ui.view.dialog.",
                "com.aether.engine.ui.view.canvas.",
                "com.aether.engine.ui.hud.", "com.aether.engine.internal."
        ));
        GUARD.assertNoDependencyOn("com.aether.engine.ui.view.internal", List.of(
                "com.aether.engine.ui.view.container.", "com.aether.engine.ui.view.dialog.",
                "com.aether.engine.ui.view.canvas.",
                "com.aether.engine.ui.hud."
        ));
        GUARD.assertNoDependencyOn("com.aether.engine.ui.view.container", List.of(
                "com.aether.engine.ui.view.dialog.", "com.aether.engine.ui.view.canvas.", "com.aether.engine.ui.hud."
        ));
        GUARD.assertNoDependencyOn("com.aether.engine.ui.view.dialog", List.of(
                "com.aether.engine.ui.view.container.", "com.aether.engine.ui.view.canvas.", "com.aether.engine.ui.hud."
        ));
        GUARD.assertNoDependencyOn("com.aether.engine.ui.view.canvas", List.of(
                "com.aether.engine.ui.view.internal.", "com.aether.engine.ui.view.container.",
                "com.aether.engine.ui.hud.", "com.aether.engine.internal."
        ));
        GUARD.assertAllPackagesNullMarked();
        GUARD.assertNoMutableStaticFields();
        GUARD.assertNoPublicListener();
        GUARD.assertPublicApiNeverExposesExcept(
                List.of("com.aether.engine.internal", "com.aether.engine.ui.view.internal"),
                List.of(
                        "com.aether.engine.internal.",
                        "com.aether.engine.ui.view.internal.",
                        "net.minecraft.",
                        "org.bukkit.craftbukkit.",
                        "ca.spottedleaf.moonrise.",
                        "ca.spottedleaf.concurrentutil.",
                        "ca.spottedleaf.common.",
                        "com.mojang.serialization.",
                        "io.netty.",
                        "it.unimi.dsi.fastutil.",
                        "com.github.benmanes.caffeine."
                ));
        GUARD.assertNoDependencyOn(List.of(
                "com.github.retrooper.packetevents.",
                "io.github.retrooper.packetevents.",
                "net.momirealms.sparrow.",
                "org.snakeyaml.",
                "net.momirealms.craftengine.",
                "net.skinsrestorer.",
                "net.milkbowl.vault.",
                "me.clip.placeholderapi.",
                "net.luckperms.api.",
                "de.bluecolored.bluemap."
        ));
        GUARD.assertNoMethodCall("org.bukkit.inventory.ItemStack", "getItemMeta");
        GUARD.assertNoMethodCall("org.bukkit.Bukkit", "getScheduler");
        GUARD.assertNoMethodCall("org.bukkit.Server", "getScheduler");
        GUARD.assertNoMethodCall("org.bukkit.Bukkit", "getOfflinePlayer");
        GUARD.assertNoMethodCall("org.bukkit.Server", "getOfflinePlayer");
        GUARD.assertNoMethodCall("org.bukkit.World", "getNearbyEntities");
        GUARD.assertNoMethodCall("org.bukkit.Material", "isAir");
        GUARD.assertNoMethodCall("net.minecraft.world.level.chunk.PalettedContainer", "recreate");
        GUARD.assertNoMethodCall("net.minecraft.world.level.chunk.PalettedContainerRO", "recreate");
        GUARD.assertNoMethodCall("net.minecraft.world.item.component.CustomData", "copyTag");
    }

    @Test
    void menuScreenEnforcesRowAndSlotBoundsWithoutServerBootstrap() {
        MenuScreen screen = MenuScreen.create(MenuKind.CHEST_3, Component.text("Aether Menu"));
        assertEquals(3, screen.rows());
        assertEquals(27, screen.size());
        assertThrows(IllegalArgumentException.class, () -> MenuKind.chestRows(0));
        assertThrows(IllegalArgumentException.class, () -> MenuKind.chestRows(7));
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
            assertEquals(SectionPos.asLong(s[0] >> 4, s[1] >> 4, s[2] >> 4),
                    PackedPos.packSection(s[0] >> 4, s[1] >> 4, s[2] >> 4));
        }
    }

    @Test
    void protocolIngressInterceptsVirtualEntitiesAndPassesThroughRealEntities() throws Exception {
        UUID playerId = UUID.randomUUID();
        List<VirtualInteraction> received = new ArrayList<>();
        CountDownLatch latch = new CountDownLatch(2);
        AtomicInteger passedThrough = new AtomicInteger();

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone())) {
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
                    ingress.createDuplexHandler(playerId, null, null));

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

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone())) {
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
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> transport.runInFrame(() -> {
                transport.runInFrame(() -> transport.writePacketToSink(sink1, new ClientboundSetTitlesAnimationPacket(1, 2, 3)));
                throw new IllegalStateException("aborted manual frame");
            }));
            assertEquals(2, sink1.explicitFlushes);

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
    void shardFrameFlushesOnceOnTaskFailureAndNeverLeaksToCaller() throws Exception {
        var failures = new AtomicInteger();
        var sink = new RecordingSink();
        var packet = new ClientboundSetTitlesAnimationPacket(1, 7, 1);
        try (var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> failures.incrementAndGet());
             var ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone())) {
            var transport = new PacketTransport(loops, ingress);
            loops.executeFor(0, () -> {
                transport.writePacketToSink(sink, packet);
                transport.runInFrame(() -> transport.writePacketToSink(sink, packet));
                throw new IllegalStateException("failed frame task");
            });
            loops.close();
            loops.termination().get(2, TimeUnit.SECONDS);
            assertEquals(1, failures.get());
            assertEquals(1, sink.explicitFlushes);
            assertEquals(0, sink.immediateFlushes);
            transport.writePacketToSink(sink, packet);
            assertEquals(1, sink.immediateFlushes);
            assertEquals(3, sink.packets.size());
        }
    }

    @Test
    void foreignFastThreadLocalThreadNeverLeaksIntoShardFrameBuffer() throws Exception {
        RecordingSink sink = new RecordingSink();
        AtomicReference<Throwable> error = new AtomicReference<>();

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone())) {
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
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone())) {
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

            // PreEncodedPacket caches encoder ChannelHandlerContext, auto-refreshes after pipeline relocation,
            // writes with voidPromise(), and closes unfinished bundles cleanly on synchronous write failure.
            var seenVoidPromises = new java.util.concurrent.atomic.AtomicInteger();
            var downstream = new io.netty.channel.ChannelOutboundHandlerAdapter() {
                @Override
                public void write(io.netty.channel.ChannelHandlerContext ctx, Object msg, io.netty.channel.ChannelPromise promise) throws Exception {
                    if (promise.isVoid()) seenVoidPromises.incrementAndGet();
                    super.write(ctx, msg, promise);
                }
            };
            EmbeddedChannel ch = new EmbeddedChannel();
            ch.pipeline().addLast("downstream", downstream);
            ch.pipeline().addLast(net.minecraft.network.HandlerNames.ENCODER, new io.netty.channel.ChannelOutboundHandlerAdapter());
            var ctx1 = PreEncodedPacket.resolveEncoderContext(ch);
            assertNotNull(ctx1);
            assertSame(ctx1, PreEncodedPacket.resolveEncoderContext(ch));

            // Relocating / replacing encoder invalidates old ctx and refreshes automatically
            ch.pipeline().replace(net.minecraft.network.HandlerNames.ENCODER, net.minecraft.network.HandlerNames.ENCODER,
                    new io.netty.channel.ChannelOutboundHandlerAdapter());
            var ctx2 = PreEncodedPacket.resolveEncoderContext(ch);
            assertNotNull(ctx2);
            assertNotSame(ctx1, ctx2);

            // Normal 3-frame aggregated bundle writes all frames using zero-allocation voidPromise()
            var alloc = io.netty.buffer.UnpooledByteBufAllocator.DEFAULT;
            var agg = alloc.buffer(12).writeInt(1).writeInt(2).writeInt(3);
            var delim = io.netty.buffer.Unpooled.unreleasableBuffer(
                    io.netty.buffer.Unpooled.wrappedBuffer(new byte[]{0x7F})).asReadOnly();
            EncodedPacketFrame.writeAggregatedToContext(ctx2, ch, agg.retainedDuplicate(), new int[]{0, 4, 8, 12}, delim, true);
            assertEquals(5, seenVoidPromises.get());
            assertEquals(5, ch.outboundMessages().size());
            Object out;
            while ((out = ch.readOutbound()) != null) io.netty.util.ReferenceCountUtil.safeRelease(out);

            // Synchronous failure mid-bundle releases underlying buffer and writes closing delimiter cleanly
            assertThrows(IndexOutOfBoundsException.class, () ->
                    EncodedPacketFrame.writeAggregatedToContext(ctx2, ch, agg.retainedDuplicate(), new int[]{0, 4, 999, 12}, delim, true));
            assertEquals(3, ch.outboundMessages().size()); // opening delimiter + slice 0 + closing delimiter
            while ((out = ch.readOutbound()) != null) io.netty.util.ReferenceCountUtil.safeRelease(out);
            assertEquals(1, agg.refCnt()); // caller ref intact, zero leaked slice refs
            agg.release();
            assertEquals(0, agg.refCnt());
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void protocolIngressDuplexObservesNettyMovementDeadbandTeleportsChunksAndDisconnect() {
        UUID playerId = UUID.randomUUID();
        UUID worldId = UUID.randomUUID();
        List<String> events = new ArrayList<>();

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone())) {
            ingress.sessions().requireCapability(SessionInternalAccess.class).setPacketObserver(new PlayerPacketObserver() {
                @Override
                public void onPlayerScale(UUID pid, Player player, @Nullable Connection conn,
                                          ClientboundUpdateAttributesPacket.AttributeSnapshot update) {
                    assertEquals(playerId, pid);
                    assertEquals(Attributes.SCALE, update.attribute());
                    events.add("scale:" + update.base() + ":" + update.modifiers().size());
                }

                @Override
                public void onPlayerWorldReset(UUID pid, @Nullable Player p, @Nullable Connection c, UUID wid) {
                    events.add("reset:" + wid);
                }

                @Override
                public void onPlayerChunkSent(UUID pid, @Nullable Player p, @Nullable Connection c, UUID wid, int cx, int cz) {
                    events.add("chunk+:" + cx + "," + cz);
                }

                @Override
                public void onPlayerChunkForgotten(UUID pid, @Nullable Player p, @Nullable Connection c, UUID wid, int cx, int cz) {
                    events.add("chunk-:" + cx + "," + cz);
                }

                @Override
                public void onPlayerPose(
                        UUID pid, @Nullable Player p, @Nullable Connection c, UUID wid,
                        double x, double y, double z, float yaw, float pitch, boolean onGround,
                        boolean hasPos, boolean emitCoarse
                ) {
                    if (emitCoarse) {
                        events.add("pos:" + (int) x + "," + (int) y + "," + (int) z);
                    }
                }
            });

            EmbeddedChannel channel = new EmbeddedChannel();
            channel.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    // swallow inbound movement packets after observation
                }
            });
            Player viewer = (Player) java.lang.reflect.Proxy.newProxyInstance(Player.class.getClassLoader(),
                    new Class<?>[]{Player.class}, (p, method, args) -> {
                        assertEquals("getEntityId", method.getName());
                        return 91;
                    });
            var handler = ingress.createDuplexHandler(playerId, viewer, worldId);
            channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, "aether_protocol_ingress", handler);

            // 1. Rotation-only packet must emit 0 position events
            channel.writeInbound(new ServerboundMovePlayerPacket.Rot(45.0F, 10.0F, true, false));
            assertTrue(events.isEmpty());

            // 2. First position fires immediately; tiny step inside 2-block deadband is suppressed; >=2 blocks fires
            channel.writeInbound(new ServerboundMovePlayerPacket.Pos(10.0, 64.0, 10.0, true, false));
            channel.writeInbound(new ServerboundMovePlayerPacket.Pos(10.5, 64.0, 10.5, true, false));
            channel.writeInbound(new ServerboundMovePlayerPacket.Pos(13.0, 64.0, 10.0, true, false));
            assertEquals(List.of("pos:10,64,10", "pos:13,64,10"), events);

            // 3. Vehicle movement observed directly on Netty thread
            channel.writeInbound(new ServerboundMoveVehiclePacket(PositionAndRotation.of(new Vec3(20.0, 64.0, 10.0), 0.0F, 0.0F), true));
            assertEquals("pos:20,64,10", events.getLast());

            // 4. Outbound relative teleport + chunk forget observed strictly after super.write
            channel.writeOutbound(ClientboundPlayerPositionPacket.of(
                    1, new PositionMoveRotation(new Vec3(5.0, 66.0, 10.0), Vec3.ZERO, 0.0F, 0.0F), Set.of(Relative.X)
            ));
            channel.writeOutbound(new ClientboundForgetLevelChunkPacket(new ChunkPos(2, -3)));
            assertEquals("pos:25,66,10", events.get(events.size() - 2));
            assertEquals("chunk-:2,-3", events.getLast());

            verifyScalePackets(channel, events);
            ingress.sessions().addListener(new com.aether.engine.session.SessionListener() {
                @Override public void onQuit(com.aether.engine.session.AetherSession session) {
                    events.add("disconnect:" + session.playerId());
                }
            });
            // 5. Outbound StartConfiguration resets play session without dropping socket
            ingress.sessions().attachSynthetic(playerId, worldId);
            events.clear();
            channel.writeOutbound(ClientboundStartConfigurationPacket.INSTANCE);
            assertNull(ingress.sessions().find(playerId));
            ingress.sessions().detachPlayer(playerId);
            assertEquals(List.of("disconnect:" + playerId), events);

            // 5b. Inbound container click records exact 15-bit stateId in channel ContainerClickRing without swallowing
            channel.writeInbound(new ServerboundContainerClickPacket(
                    9, 42, (short) 13, (byte) 0, ContainerInput.PICKUP, Int2ObjectMaps.emptyMap(), HashedStack.EMPTY
            ));
            ContainerClickRing clickRing = channel.attr(ContainerClickRing.CHANNEL_KEY).get();
            assertEquals(42, clickRing.consumeStateId(9, 13, 0));

            // 6. Configuration clears the old binding. Only the newly seeded entity can report scale.
            ingress.sessions().attachSynthetic(playerId, worldId);
            events.clear();
            var scale = new AttributeInstance(Attributes.SCALE, ignored -> {});
            channel.writeOutbound(new ClientboundUpdateAttributesPacket(91, List.of(scale)));
            handler.seedFromEntityThread(playerId, viewer, 92, worldId, 0, 64, 0, 0, 0, true);
            channel.writeOutbound(new ClientboundUpdateAttributesPacket(91, List.of(scale)));
            channel.writeOutbound(new ClientboundUpdateAttributesPacket(92, List.of(scale)));
            assertEquals(List.of("scale:1.0:0"), events);
            events.clear();
            channel.finishAndReleaseAll();
            assertEquals(List.of("disconnect:" + playerId), events);
        }
    }

    private static void verifyScalePackets(EmbeddedChannel channel, List<String> events) {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var scale = new AttributeInstance(Attributes.SCALE, ignored -> {});
        scale.setBaseValue(1.75);
        var health = new AttributeInstance(Attributes.MAX_HEALTH, ignored -> {});
        events.clear();
        channel.writeOutbound(new ClientboundUpdateAttributesPacket(92, List.of(scale)));
        channel.writeOutbound(new ClientboundUpdateAttributesPacket(91, List.of(health)));
        assertTrue(events.isEmpty());
        channel.writeOutbound(new ClientboundUpdateAttributesPacket(91, List.of(health, scale)));
        scale.addTransientModifier(new AttributeModifier(net.minecraft.resources.Identifier.parse("test:enlarge"),
                0.5, AttributeModifier.Operation.ADD_VALUE));
        var modified = new ClientboundUpdateAttributesPacket(91, List.of(scale));
        scale.setBaseValue(0.75);
        channel.writeOutbound(new ClientboundBundlePacket(List.of(modified,
                new ClientboundUpdateAttributesPacket(92, List.of(scale)),
                new ClientboundUpdateAttributesPacket(91, List.of(scale)))));
        assertEquals(List.of("scale:1.75:0", "scale:1.75:1", "scale:0.75:1"), events);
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
