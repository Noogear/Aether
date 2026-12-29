package com.aether.engine.protocol;

import static org.junit.jupiter.api.Assertions.assertNull;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.engine.internal.ContainerClickRing;
import com.aether.engine.internal.ExternalMountAccess;
import com.aether.engine.session.SessionRegistry;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.bukkit.craftbukkit.block.data.CraftBlockData;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link PacketTags}, zero-copy bundle passthrough and rewriting, pipeline ordering
 * warnings, and single-instance {@link ContainerClickRing} binding across entity-thread seeding.
 */
final class ProtocolPipelineTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void packetTagsClassifiesSubclassesAndUnknownPackets() {
        assertEquals(PacketTags.IN_MOVE, PacketTags.tagOf(ServerboundMovePlayerPacket.Pos.class));
        assertEquals(PacketTags.IN_MOVE, PacketTags.tagOf(ServerboundMovePlayerPacket.Rot.class));
        assertEquals(PacketTags.IN_MOVE, PacketTags.tagOf(ServerboundMovePlayerPacket.PosRot.class));
        assertEquals(PacketTags.IN_ATTACK, PacketTags.tagOf(ServerboundAttackPacket.class));
        assertEquals(PacketTags.IN_ACCEPT_TELEPORT, PacketTags.tagOf(ServerboundAcceptTeleportationPacket.class));
        assertEquals(PacketTags.OUT_BUNDLE, PacketTags.tagOf(ClientboundBundlePacket.class));
        assertEquals(PacketTags.NONE, PacketTags.tagOf(ClientboundSetTitlesAnimationPacket.class));
        assertTrue(PacketTags.hasInbound(ServerboundMovePlayerPacket.Pos.class));
        assertTrue(PacketTags.hasInbound(ServerboundAcceptTeleportationPacket.class));
        assertFalse(PacketTags.hasOutbound(ServerboundMovePlayerPacket.Pos.class));
        assertFalse(PacketTags.hasOutbound(ServerboundAcceptTeleportationPacket.class));
        assertTrue(PacketTags.hasOutbound(ClientboundBundlePacket.class));
        assertFalse(PacketTags.hasInbound(ClientboundSetTitlesAnimationPacket.class));
    }

    @Test
    void stoppingIngressClearsRoutesButPreservesMountStateUntilFinalClose() {
        try (var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> {
            throw new AssertionError(ex);
        }); var sessions = SessionRegistry.forStandalone();
             var pipeline = new ProtocolPipeline(loops, sessions)) {
            pipeline.registerEntity(7, ignored -> {});
            assertEquals(1, pipeline.registeredRouteCount());
            pipeline.stopIngress();
            assertEquals(0, pipeline.registeredRouteCount());
            assertSame(pipeline.externalMounts(), sessions.requireCapability(ExternalMountAccess.class));
        }
    }

    @Test
    void preservesUntouchedBundleIdentityRewritesMatchingAndWarnsOnMisplacedHandler() {
        UUID playerId = UUID.randomUUID();
        UUID worldId = UUID.randomUUID();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> {
            throw new AssertionError(ex);
        }); SessionRegistry sessions = SessionRegistry.forStandalone();
             ProtocolPipeline pipeline = new ProtocolPipeline(loops, sessions)) {
            EmbeddedChannel channel = new EmbeddedChannel();
            try {
                channel.pipeline().addLast("packetevents", new ChannelDuplexHandler());
                channel.pipeline().addLast(ProtocolPipeline.HANDLER_NAME,
                        pipeline.createDuplexHandler(playerId, null, worldId));
                assertTrue(pipeline.hasPipelineOrderWarning());

                ClientboundBundlePacket untouched = new ClientboundBundlePacket(
                        List.of(new ClientboundSetTitlesAnimationPacket(1, 2, 3))
                );
                channel.writeOutbound(untouched);
                assertSame(untouched, channel.readOutbound());

                int vehicleId = 55;
                int virtualId = 0x2000_0055;
                pipeline.externalMounts().register(vehicleId, new ExternalMountAccess.Binding() {
                    @Override public int[] allPassengerIds() { return new int[]{virtualId}; }
                    @Override public int[] passengersFor(@Nullable UUID viewerId) { return new int[]{virtualId}; }
                });
                ClientboundAddEntityPacket add = new ClientboundAddEntityPacket(
                        vehicleId, UUID.randomUUID(), 0.0, 64.0, 0.0, 0.0F, 0.0F,
                        EntityTypes.PLAYER, 0, Vec3.ZERO, 0.0F
                );
                ClientboundBundlePacket bundle = new ClientboundBundlePacket(List.of(add));
                channel.writeOutbound(bundle);
                assertSame(bundle, channel.readOutbound());
                ClientboundSetPassengersPacket replay = assertInstanceOf(ClientboundSetPassengersPacket.class, channel.readOutbound());
                assertArrayEquals(new int[]{virtualId}, replay.getPassengers());

                ClientboundSetPassengersPacket vanilla = ExternalMountRegistry.encodePassengersPacket(vehicleId, new int[]{9});
                ClientboundBundlePacket withPax = new ClientboundBundlePacket(List.of(vanilla));
                channel.writeOutbound(withPax);
                ClientboundBundlePacket rewritten = assertInstanceOf(ClientboundBundlePacket.class, channel.readOutbound());
                assertNotSame(withPax, rewritten);
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void channelClickRingReceivesClicksAfterEntityThreadSeedingWithAttachedSession() {
        UUID playerId = UUID.randomUUID();
        UUID worldId = UUID.randomUUID();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> {
            throw new AssertionError(ex);
        }); SessionRegistry sessions = SessionRegistry.forStandalone();
             ProtocolPipeline pipeline = new ProtocolPipeline(loops, sessions)) {
            sessions.attachSynthetic(playerId, worldId);
            ProtocolDuplexHandler handler = pipeline.createDuplexHandler(playerId, null, worldId);
            EmbeddedChannel channel = new EmbeddedChannel();
            channel.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelInboundHandlerAdapter() {
                @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {}
            });
            channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, ProtocolPipeline.HANDLER_NAME, handler);
            try {
                ContainerClickRing bound = channel.attr(ContainerClickRing.CHANNEL_KEY).get();
                handler.seedFromEntityThread(playerId, null, 0, worldId, 1.0, 64.0, 2.0, 0.0F, 0.0F, true);
                assertSame(bound, channel.attr(ContainerClickRing.CHANNEL_KEY).get());
                channel.writeInbound(new ServerboundContainerClickPacket(
                        4, 17, (short) 6, (byte) 1, ContainerInput.PICKUP, Int2ObjectMaps.emptyMap(), HashedStack.EMPTY
                ));
                assertEquals(17, bound.consumeStateId(4, 6, 1));
            } finally {
                channel.finishAndReleaseAll();
            }
        }
    }

    @Test
    void queuedInstallCannotSurviveShutdownOrRemoveNextOwner() {
        var channel = new EmbeddedChannel();
        channel.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelInboundHandlerAdapter());
        try (var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> { throw new AssertionError(ex); });
             var pipeline = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             var next = new ProtocolPipeline(loops, SessionRegistry.forStandalone())) {
            var id = UUID.randomUUID();
            pipeline.install(channel, pipeline.createDuplexHandler(id, null, null));
            channel.eventLoop().execute(() -> pipeline.install(channel, pipeline.createDuplexHandler(id, null, null)));
            pipeline.stopIngress();
            var owner = next.createDuplexHandler(id, null, null);
            next.install(channel, owner);
            var ring = channel.attr(ContainerClickRing.CHANNEL_KEY).get();
            channel.runPendingTasks();
            assertSame(ring, channel.attr(ContainerClickRing.CHANNEL_KEY).get());
            assertSame(owner, channel.pipeline().get(ProtocolPipeline.HANDLER_NAME));
            next.stopIngress();
            channel.runPendingTasks();
            assertNull(channel.pipeline().get(ProtocolPipeline.HANDLER_NAME));
            assertNull(channel.attr(ContainerClickRing.CHANNEL_KEY).get());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void duplexHandlerRewritesVirtualBlockPacketsAndWrapsInboundActions() {
        UUID playerId = UUID.randomUUID();
        UUID worldId = UUID.randomUUID();
        BlockPos anchor = new BlockPos(8, 80, 8);
        var stone = CraftBlockData.createData(Blocks.STONE.defaultBlockState());
        java.util.List<Object> inboundSeen = new java.util.ArrayList<>();

        try (var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> { throw new AssertionError(ex); });
             var sessions = SessionRegistry.forStandalone();
             var pipeline = new ProtocolPipeline(loops, sessions)) {
            var access = new com.aether.engine.internal.VirtualBlockAccess() {
                @Override public boolean hasAnchors() { return true; }
                @Override public @Nullable Packet<ServerGamePacketListener> interceptPlayerAction(
                        @Nullable UUID w, @Nullable UUID p, ServerboundPlayerActionPacket pkt) {
                    if (!worldId.equals(w) || !anchor.equals(pkt.getPos())) return null;
                    return new Packet<>() {
                        @Override public net.minecraft.network.protocol.PacketType<? extends Packet<ServerGamePacketListener>> type() {
                            return pkt.type();
                        }
                        @Override public void handle(ServerGamePacketListener l) {}
                    };
                }
                @Override public @Nullable Packet<ServerGamePacketListener> interceptUseItemOn(
                        @Nullable UUID w, @Nullable UUID p, ServerboundUseItemOnPacket pkt) {
                    return null;
                }
                @Override public ClientboundBlockUpdatePacket rewriteBlockUpdate(
                        @Nullable UUID w, @Nullable UUID p, org.bukkit.entity.@Nullable Player v, ClientboundBlockUpdatePacket pkt) {
                    return worldId.equals(w) && anchor.equals(pkt.getPos())
                            ? new ClientboundBlockUpdatePacket(anchor, stone.getState()) : pkt;
                }
                @Override public ClientboundSectionBlocksUpdatePacket rewriteSectionUpdate(
                        @Nullable UUID w, @Nullable UUID p, org.bukkit.entity.@Nullable Player v, ClientboundSectionBlocksUpdatePacket pkt) {
                    return pkt;
                }
                @Override public ClientboundBundlePacket rewriteBundle(
                        @Nullable UUID w, @Nullable UUID p, org.bukkit.entity.@Nullable Player v, ClientboundBundlePacket bundle) {
                    return bundle;
                }
                @Override public void collectChunkOverlays(
                        @Nullable UUID w, @Nullable UUID p, org.bukkit.entity.@Nullable Player v,
                        int cx, int cz, List<ClientboundBlockUpdatePacket> out) {}
                @Override public void onWorldReset(@Nullable UUID p) {}
            };
            try (var ignored = pipeline.bindVirtualBlocks(access)) {
                var channel = new EmbeddedChannel();
                channel.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelInboundHandlerAdapter() {
                    @Override public void channelRead(ChannelHandlerContext ctx, Object msg) { inboundSeen.add(msg); }
                });
                channel.pipeline().addBefore(HandlerNames.PACKET_HANDLER, ProtocolPipeline.HANDLER_NAME,
                        pipeline.createDuplexHandler(playerId, null, worldId));
                try {
                    var rawUpdate = new ClientboundBlockUpdatePacket(anchor, Blocks.BEDROCK.defaultBlockState());
                    channel.writeOutbound(rawUpdate);
                    var rewritten = assertInstanceOf(ClientboundBlockUpdatePacket.class, channel.readOutbound());
                    assertEquals(Blocks.STONE.defaultBlockState(), rewritten.getBlockState());

                    var action = new ServerboundPlayerActionPacket(
                            ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK, anchor, Direction.UP, 1
                    );
                    channel.writeInbound(action);
                    assertEquals(1, inboundSeen.size());
                    assertNotSame(action, inboundSeen.getFirst());

                    var useOther = new ServerboundUseItemOnPacket(
                            InteractionHand.MAIN_HAND,
                            new BlockHitResult(Vec3.atCenterOf(anchor), Direction.UP, anchor, false),
                            2
                    );
                    channel.writeInbound(useOther);
                    assertEquals(2, inboundSeen.size());
                    assertSame(useOther, inboundSeen.get(1));
                } finally {
                    channel.finishAndReleaseAll();
                }
            }
        }
    }

}
