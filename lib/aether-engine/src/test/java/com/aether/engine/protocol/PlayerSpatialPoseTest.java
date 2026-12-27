package com.aether.engine.protocol;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerPose;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.spatial.PlayerSpatialSnapshot;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.core.PositionAndRotation;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundAttackPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundMoveVehiclePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies dual-channel Netty high-frequency pose tracking (rotation-only, jump onGround transitions,
 * vehicle movement, relative teleport rotation, zero-allocation {@link PlayerPose}, and lazy snapshot
 * caching) without triggering coarse 2-block deadband position scans.
 */
final class PlayerSpatialPoseTest {

    @Test
    void disconnectNotificationsDoNotRemoveTheReplacementPlayersPose() {
        UUID id = UUID.randomUUID(), world = UUID.randomUUID();
        try (var sessions = SessionRegistry.forStandalone();
             var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> { throw new AssertionError(ex); });
             var ingress = new ProtocolPipeline(loops, sessions);
             var spatial = new PlayerSpatialService(ingress)) {
            var rejoin = sessions.keys().<Boolean>register("test:rejoin", null, _ -> {
                sessions.attachSynthetic(id, world);
                sessions.requireCapability(SpatialTrackAccess.class).packetObserver()
                        .onPlayerPose(id, null, null, world, 42, 80, 7, 0, 0, true, true, false);
            }, false);
            sessions.attachSynthetic(id, world).set(rejoin, true);
            sessions.detachPlayer(id);
            PlayerPose pose = new PlayerPose();
            assertTrue(spatial.readPose(id, pose));
            assertEquals(42, pose.x());
            assertEquals(1, spatial.trackedPlayerCount());
        }
    }

    @Test
    void highFrequencyPoseCapturesRotStatusJumpVehicleAndRelativeTeleportWithoutBreakingDeadband() {
        UUID playerId = UUID.randomUUID();
        UUID worldId = UUID.randomUUID();
        AtomicInteger coarseMoves = new AtomicInteger();

        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, sessions);
             PlayerSpatialService spatial = new PlayerSpatialService(ingress)) {
            sessions.requireCapability(SpatialTrackAccess.class).addInternalObserver(countingObserver(coarseMoves));

            EmbeddedChannel ch = new EmbeddedChannel();
            ch.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelInboundHandlerAdapter() {
                @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {}
            });
            ch.pipeline().addBefore(HandlerNames.PACKET_HANDLER, "aether_protocol_ingress",
                    ingress.createDuplexHandler(playerId, null, worldId));

            PlayerPose pose = new PlayerPose();
            assertFalse(spatial.readPose(playerId, pose));

            // 1. Initial PosRot populates pose + triggers 1 coarse move
            ch.writeInbound(new ServerboundMovePlayerPacket.PosRot(10.0, 64.0, 20.0, 45.0F, -10.0F, true, false));
            assertEquals(1, coarseMoves.get());
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(10.0, pose.x(), 1e-6);
            assertEquals(45.0F, pose.yaw(), 1e-4F);
            assertEquals(-10.0F, pose.pitch(), 1e-4F);
            assertTrue(pose.onGround());
            long seq1 = pose.poseSeq();

            // Repeated snapshot() without new packets hits lazy cache (same instance, 0 allocation)
            PlayerSpatialSnapshot snap1 = spatial.snapshot(playerId);
            assertNotNull(snap1);
            assertSame(snap1, spatial.snapshot(playerId));
            assertEquals(0, snap1.chunkX());
            assertEquals(1, snap1.chunkZ());

            // 2. In-place head nod/shake (Rot packet) updates yaw/pitch/onGround immediately with 0 coarse moves!
            ch.writeInbound(new ServerboundMovePlayerPacket.Rot(120.0F, 35.0F, false, false));
            assertEquals(1, coarseMoves.get());
            assertTrue(spatial.readPose(playerId, pose));
            assertTrue(pose.poseSeq() > seq1);
            assertEquals(120.0F, pose.yaw(), 1e-4F);
            assertEquals(35.0F, pose.pitch(), 1e-4F);
            assertFalse(pose.onGround());

            // 3. Sub-deadband jump step (0.42 blocks) updates Y and onGround without firing coarse move
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(10.0, 64.42, 20.0, false, false));
            assertEquals(1, coarseMoves.get());
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(64.42, pose.y(), 1e-6);
            assertEquals(120.0F, pose.yaw(), 1e-4F);
            assertFalse(pose.onGround());

            // 4. StatusOnly landing flips onGround back to true
            ch.writeInbound(new ServerboundMovePlayerPacket.StatusOnly(true, false));
            assertEquals(1, coarseMoves.get());
            assertTrue(spatial.readPose(playerId, pose));
            assertTrue(pose.onGround());

            // 5. Vehicle packet updates position, yaw, pitch, and onGround
            ch.writeInbound(new ServerboundMoveVehiclePacket(PositionAndRotation.of(new Vec3(15.0, 65.0, 20.0), -90.0F, 5.0F), false));
            assertEquals(2, coarseMoves.get());
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(15.0, pose.x(), 1e-6);
            assertEquals(-90.0F, pose.yaw(), 1e-4F);
            assertEquals(5.0F, pose.pitch(), 1e-4F);
            assertFalse(pose.onGround());

            // 6. Outbound relative teleport updates relative Y_ROT and X_ROT accurately
            ch.writeOutbound(ClientboundPlayerPositionPacket.of(
                    7, new PositionMoveRotation(new Vec3(2.0, 70.0, 20.0), Vec3.ZERO, 30.0F, 10.0F),
                    Set.of(Relative.X, Relative.Y_ROT, Relative.X_ROT)
            ));
            assertEquals(3, coarseMoves.get());
            PlayerSpatialSnapshot afterTp = spatial.snapshot(playerId);
            assertNotNull(afterTp);
            assertEquals(17.0, afterTp.x(), 1e-6);
            assertEquals(-60.0F, afterTp.yaw(), 1e-4F);
            assertEquals(15.0F, afterTp.pitch(), 1e-4F);

            ch.finishAndReleaseAll();
        }
    }

    @Test
    void playerInputTracksWasdJumpRisingEdgesAndPropagatesSneakingToAttackInteractions() throws Exception {
        UUID playerId = UUID.randomUUID();
        UUID worldId = UUID.randomUUID();
        int virtualEntityId = 777_001;
        AtomicInteger coarseMoves = new AtomicInteger();

        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, sessions);
             PlayerSpatialService spatial = new PlayerSpatialService(ingress)) {
            sessions.requireCapability(SpatialTrackAccess.class).addInternalObserver(countingObserver(coarseMoves));

            AtomicReference<VirtualInteraction> lastAttack = new AtomicReference<>();
            AtomicReference<CountDownLatch> latchRef = new AtomicReference<>(new CountDownLatch(1));
            ingress.registerEntity(virtualEntityId, ev -> {
                lastAttack.set(ev);
                latchRef.get().countDown();
            });

            EmbeddedChannel ch = new EmbeddedChannel();
            ch.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelInboundHandlerAdapter() {
                @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {}
            });
            ch.pipeline().addBefore(HandlerNames.PACKET_HANDLER, "aether_protocol_ingress",
                    ingress.createDuplexHandler(playerId, null, worldId));

            // Seed initial position
            ch.writeInbound(new ServerboundMovePlayerPacket.PosRot(5.0, 64.0, 5.0, 0.0F, 0.0F, true, false));
            assertEquals(1, coarseMoves.get());

            PlayerPose pose = new PlayerPose();
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(0L, pose.jumpSeq());
            assertFalse(pose.sneaking());

            // 1. Forward + Jump + Shift + Sprint input increments jumpSeq once and sets all input flags with 0 coarse moves
            ch.writeInbound(new ServerboundPlayerInputPacket(new Input(true, false, false, true, true, true, true)));
            assertEquals(1, coarseMoves.get());
            assertTrue(spatial.readPose(playerId, pose));
            assertTrue(pose.forward() && pose.right() && pose.jumping() && pose.sneaking() && pose.sprinting());
            assertFalse(pose.backward() || pose.left());
            assertEquals(1L, pose.jumpSeq());

            // 2. Holding jump across subsequent packet does NOT re-increment jumpSeq (strict rising edge)
            ch.writeInbound(new ServerboundPlayerInputPacket(new Input(true, false, false, false, true, true, false)));
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(1L, pose.jumpSeq());

            // 3. ServerboundAttackPacket while holding shift delivers VirtualInteraction(ATTACK, sneaking = true)
            ch.writeInbound(new ServerboundAttackPacket(virtualEntityId));
            assertTrue(latchRef.get().await(2, TimeUnit.SECONDS));
            assertNotNull(lastAttack.get());
            assertEquals(VirtualInteraction.Kind.ATTACK, lastAttack.get().kind());
            assertTrue(lastAttack.get().sneaking());

            // 4. Release shift & jump, then press jump again -> jumpSeq == 2 and ATTACK delivers sneaking = false
            ch.writeInbound(new ServerboundPlayerInputPacket(Input.EMPTY));
            ch.writeInbound(new ServerboundPlayerInputPacket(new Input(false, false, false, false, true, false, false)));
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(2L, pose.jumpSeq());
            assertFalse(pose.sneaking());

            latchRef.set(new CountDownLatch(1));
            ch.writeInbound(new ServerboundAttackPacket(virtualEntityId));
            assertTrue(latchRef.get().await(2, TimeUnit.SECONDS));
            assertFalse(lastAttack.get().sneaking());

            ch.finishAndReleaseAll();
        }
    }

    @Test
    void teleportGateDropsInFlightMovesUntilMatchingConfirmAndHandlesTimeoutOrReset() {
        UUID playerId = UUID.randomUUID();
        UUID worldId = UUID.randomUUID();
        AtomicInteger coarseMoves = new AtomicInteger();

        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, sessions);
             PlayerSpatialService spatial = new PlayerSpatialService(ingress)) {
            sessions.requireCapability(SpatialTrackAccess.class).addInternalObserver(countingObserver(coarseMoves));
            EmbeddedChannel ch = createEmbeddedChannel(ingress, playerId, worldId);
            PlayerPose pose = new PlayerPose();

            ch.writeInbound(new ServerboundMovePlayerPacket.PosRot(10.0, 64.0, 20.0, 0.0F, 0.0F, true, false));
            ch.writeOutbound(ClientboundPlayerPositionPacket.of(
                    7, new PositionMoveRotation(new Vec3(100.0, 70.0, 200.0), Vec3.ZERO, 90.0F, 0.0F), Set.of()
            ));
            assertEquals(2, coarseMoves.get());
            assertTrue(spatial.readPose(playerId, pose));
            long tpSeq = pose.poseSeq();

            // Stale in-flight player/vehicle packets and mismatched teleport IDs are ignored
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(11.0, 64.0, 20.0, true, false));
            ch.writeInbound(new ServerboundMoveVehiclePacket(PositionAndRotation.of(new Vec3(12.0, 64.0, 20.0), 0.0F, 0.0F), true));
            ch.writeInbound(new ServerboundAcceptTeleportationPacket(6, 100.0, 70.0, 200.0, 90.0F, 0.0F));
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(13.0, 64.0, 20.0, true, false));
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(100.0, pose.x(), 1e-6);
            assertEquals(tpSeq, pose.poseSeq());
            assertEquals(2, coarseMoves.get());

            // Matching teleport confirm unblocks subsequent movement packets
            ch.writeInbound(new ServerboundAcceptTeleportationPacket(7, 100.0, 70.0, 200.0, 90.0F, 0.0F));
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(105.0, 70.0, 200.0, true, false));
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(105.0, pose.x(), 1e-6);
            assertEquals(3, coarseMoves.get());

            ch.finishAndReleaseAll();
        }

        IngressPoseState state = new IngressPoseState();
        state.armTeleportGate(9, 1_000L);
        assertTrue(state.isAwaitingTeleport(1_000L + IngressPoseState.TELEPORT_TIMEOUT_NANOS - 1L));
        assertFalse(state.isAwaitingTeleport(1_000L + IngressPoseState.TELEPORT_TIMEOUT_NANOS));
        state.armTeleportGate(10, 5_000L);
        state.reset();
        assertFalse(state.isAwaitingTeleport(5_000L));
    }

    @Test
    void rejectsOutOfBoundsCoordsDeduplicatesStaticPacketsAndWritesSeqLockOncePerMove() {
        UUID playerId = UUID.randomUUID();
        UUID worldId = UUID.randomUUID();
        AtomicInteger coarseMoves = new AtomicInteger();

        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, sessions);
             PlayerSpatialService spatial = new PlayerSpatialService(ingress)) {
            sessions.requireCapability(SpatialTrackAccess.class).addInternalObserver(countingObserver(coarseMoves));
            EmbeddedChannel ch = createEmbeddedChannel(ingress, playerId, worldId);
            PlayerPose pose = new PlayerPose();

            // Single SeqLock write (version 0 -> 2) even when both pose and coarse position fire
            ch.writeInbound(new ServerboundMovePlayerPacket.PosRot(10.0, 64.0, 20.0, 30.0F, -5.0F, true, false));
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(2L, pose.poseSeq());
            assertEquals(1, coarseMoves.get());
            PlayerSpatialSnapshot snap = spatial.snapshot(playerId);

            // Identical keepalive packets do not bump poseSeq or invalidate snapshot cache
            ch.writeInbound(new ServerboundMovePlayerPacket.PosRot(10.0, 64.0, 20.0, 30.0F, -5.0F, true, false));
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(10.0, 64.0, 20.0, true, false));
            ch.writeInbound(new ServerboundMovePlayerPacket.StatusOnly(true, false));
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(2L, pose.poseSeq());
            assertSame(snap, spatial.snapshot(playerId));

            // Out-of-bounds and non-finite coordinates are rejected before touching state or index
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(30_000_001.0, 64.0, 20.0, true, false));
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(10.0, 20_000_001.0, 20.0, true, false));
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(Double.NaN, 64.0, 20.0, true, false));
            ch.writeInbound(new ServerboundMoveVehiclePacket(
                    PositionAndRotation.of(new Vec3(40_000_000.0, 64.0, 20.0), 0.0F, 0.0F), true));
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(10.0, pose.x(), 1e-6);
            assertEquals(2L, pose.poseSeq());
            assertEquals(1, coarseMoves.get());

            // Next valid coarse move bumps SeqLock exactly once (2 -> 4)
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(14.0, 64.0, 20.0, true, false));
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(4L, pose.poseSeq());
            assertEquals(2, coarseMoves.get());

            ch.finishAndReleaseAll();
        }
    }

    @Test
    void verticalMovementTriggers3DDeadbandAndSkipsDeadbandUntilObserverRegistered() {
        UUID playerId = UUID.randomUUID();
        UUID worldId = UUID.randomUUID();
        AtomicInteger coarseMoves = new AtomicInteger();

        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, sessions);
             PlayerSpatialService spatial = new PlayerSpatialService(ingress)) {
            EmbeddedChannel ch = createEmbeddedChannel(ingress, playerId, worldId);
            PlayerPose pose = new PlayerPose();

            // Without coarse observers, pose still updates cleanly without arming deadband state
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(10.0, 64.0, 20.0, true, false));
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(14.0, 64.0, 20.0, true, false));
            assertTrue(spatial.readPose(playerId, pose));
            assertEquals(14.0, pose.x(), 1e-6);
            assertEquals(4L, pose.poseSeq());

            // Registering an observer later triggers initial coarse notification even on same-position packet
            sessions.requireCapability(SpatialTrackAccess.class).addInternalObserver(countingObserver(coarseMoves));
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(14.0, 64.0, 20.0, true, false));
            assertEquals(1, coarseMoves.get());

            // Vertical movement within 2-block 3D deadband is suppressed; >= 2 blocks fires
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(14.0, 65.5, 20.0, true, false));
            assertEquals(1, coarseMoves.get());
            ch.writeInbound(new ServerboundMovePlayerPacket.Pos(14.0, 66.5, 20.0, true, false));
            assertEquals(2, coarseMoves.get());

            ch.finishAndReleaseAll();
        }
    }

    private static EmbeddedChannel createEmbeddedChannel(ProtocolPipeline ingress, UUID playerId, UUID worldId) {
        EmbeddedChannel ch = new EmbeddedChannel();
        ch.pipeline().addLast(HandlerNames.PACKET_HANDLER, new ChannelInboundHandlerAdapter() {
            @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {}
        });
        ch.pipeline().addBefore(HandlerNames.PACKET_HANDLER, "aether_protocol_ingress",
                ingress.createDuplexHandler(playerId, null, worldId));
        return ch;
    }

    private static SpatialTrackAccess.SpatialObserver countingObserver(AtomicInteger coarseMoves) {
        return new SpatialTrackAccess.SpatialObserver() {
            @Override public void onPositionChanged(UUID pid, UUID wid, double x, double y, double z) {
                coarseMoves.incrementAndGet();
            }
        };
    }

    private static ShardedEventLoopGroup.Scheduler queuedScheduler(java.util.ArrayDeque<Runnable> tasks) {
        return new ShardedEventLoopGroup.Scheduler() {
            @Override public void runAsync(Runnable task) { tasks.add(task); }
            @Override public Registration runAsyncRepeating(long delay, long period, Runnable task) {
                throw new AssertionError("A position observer must not start a clock");
            }
        };
    }

    @Test
    void chunkChangesAndVoidCrossingsAreIndependentOfCoarseMovement() {
        var tasks = new java.util.ArrayDeque<Runnable>();
        UUID id = UUID.randomUUID(), world = UUID.randomUUID(), other = UUID.randomUUID();
        var chunks = new java.util.ArrayList<Integer>();
        var crossings = new java.util.ArrayList<UUID>();
        try (var sessions = SessionRegistry.forStandalone();
             var loops = new ShardedEventLoopGroup(queuedScheduler(tasks), 1, ex -> { throw new AssertionError(ex); });
             var ingress = new ProtocolPipeline(loops, sessions);
             var spatial = new PlayerSpatialService(ingress);
             var listener = spatial.onChunkChanged((pid, wid, x, z) -> chunks.add(x));
             var floor = spatial.onDescendBelow(world, -66, crossings::add)) {
            var observer = sessions.requireCapability(SpatialTrackAccess.class).packetObserver();
            sessions.attachSynthetic(id, world);
            assertFalse(observer.tracksCoarsePosition());
            var poses = new IngressPoseState();
            poses.observeMove(observer, id, null, null, world, new ServerboundMovePlayerPacket.Pos(-15, -64, 0, true, false));
            assertTrue(chunks.isEmpty());
            tasks.removeFirst().run();
            assertEquals(java.util.List.of(-1), chunks);
            poses.observeMove(observer, id, null, null, world, new ServerboundMovePlayerPacket.Pos(-0.1, -66, 0, true, false));
            assertTrue(tasks.isEmpty());
            poses.observeMove(observer, id, null, null, world, new ServerboundMovePlayerPacket.Pos(-0.1, -66.01, 0, true, false));
            poses.observeMove(observer, id, null, null, world, new ServerboundMovePlayerPacket.Pos(-0.1, -69, 0, true, false));
            assertTrue(crossings.isEmpty());
            tasks.removeFirst().run();
            assertEquals(java.util.List.of(id), crossings);
            assertEquals(1, chunks.size());
            observer.onPlayerPose(id, null, null, world, 0, -65, 0, 0, 0, true, true, false);
            observer.onPlayerPose(id, null, null, world, 16, -65, 0, 0, 0, true, true, false);
            tasks.removeFirst().run();
            assertEquals(java.util.List.of(-1, 1), chunks);
            observer.onPlayerWorldReset(id, null, null, other);
            observer.onPlayerPose(id, null, null, other, 16, -65, 0, 0, 0, true, true, false);
            tasks.removeFirst().run();
            observer.onPlayerPose(id, null, null, other, 16, -67, 0, 0, 0, true, true, false);
            assertTrue(tasks.isEmpty());
            assertEquals(java.util.List.of(-1, 1, 1), chunks);
        }
    }

    @Test
    void pendingDescentIsDroppedOnUnsubscribeAndWorldReset() {
        var tasks = new java.util.ArrayDeque<Runnable>();
        UUID id = UUID.randomUUID(), world = UUID.randomUUID();
        var calls = new AtomicInteger();
        try (var sessions = SessionRegistry.forStandalone();
             var loops = new ShardedEventLoopGroup(queuedScheduler(tasks), 1, ex -> { throw new AssertionError(ex); });
             var ingress = new ProtocolPipeline(loops, sessions);
             var spatial = new PlayerSpatialService(ingress)) {
            sessions.attachSynthetic(id, world);
            var observer = sessions.requireCapability(SpatialTrackAccess.class).packetObserver();
            var floor = spatial.onDescendBelow(world, 0, player -> calls.incrementAndGet());
            observer.onPlayerPose(id, null, null, world, 0, -1, 0, 0, 0, false, true, false);
            floor.close();
            tasks.removeFirst().run();
            assertEquals(0, calls.get());
            try (var watch = spatial.onDescendBelow(world, 0, player -> calls.incrementAndGet())) {
                observer.onPlayerPose(id, null, null, world, 0, 0, 0, 0, 0, false, true, false);
                observer.onPlayerPose(id, null, null, world, 0, -1, 0, 0, 0, false, true, false);
                observer.onPlayerWorldReset(id, null, null, UUID.randomUUID());
                tasks.removeFirst().run();
                assertEquals(0, calls.get());
            }
        }
    }

    @Test
    void onlyChunkTransitionsReachThePublicQueueAndStalePositionsNeverSurviveQuit() {
        var tasks = new java.util.ArrayDeque<Runnable>();
        var scheduler = queuedScheduler(tasks);
        UUID id = UUID.randomUUID(), world = UUID.randomUUID();
        var calls = new AtomicInteger();
        try (var sessions = SessionRegistry.forStandalone();
             var loops = new ShardedEventLoopGroup(scheduler, 1, ex -> { throw new AssertionError(ex); });
             var ingress = new ProtocolPipeline(loops, sessions);
             var spatial = new PlayerSpatialService(ingress);
             var listener = spatial.onChunkChanged((pid, wid, x, z) -> calls.incrementAndGet())) {
            var observer = sessions.requireCapability(SpatialTrackAccess.class).packetObserver();
            sessions.attachSynthetic(id, world);
            observer.onPlayerWorldReset(id, null, null, world);
            observer.onPlayerChunkSent(id, null, null, world, 0, 0);
            observer.onPlayerChunkForgotten(id, null, null, world, 0, 0);
            sessions.detachPlayer(id);
            assertTrue(tasks.isEmpty());
            sessions.attachSynthetic(id, world);
            observer.onPlayerPose(id, null, null, world, 4, 80, 0, 0, 0, true, true, true);
            observer.onPlayerPose(id, null, null, world, 9, 80, 0, 0, 0, true, true, true);
            assertEquals(1, tasks.size());
            sessions.detachPlayer(id);
            tasks.removeFirst().run();
            assertEquals(0, calls.get());
            assertTrue(tasks.isEmpty());
        }
    }
}
