package com.aether.engine.scene;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.particle.ParticleBudget;
import com.aether.engine.particle.ParticleFx;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link SceneEngine} per-viewer budget group quotas (owner exemption, nearest-first ring
 * admission, runtime cap reduction, hysteresis nearest-swap, clean release on close), dual-baseline
 * {@link SceneMoveLod} accuracy across near/far/late-join/transition/detached-node paths, and
 * budgeted distance-culled {@link SceneHandle#emitParticle}.
 */
final class SceneCrowdAndLodTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void budgetGroupCapsThirdPartyScenesExemptsOwnerPrioritizesNearestAndRebalances() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID viewerId = UUID.randomUUID();
        Player viewer = stubPlayer(viewerId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger ids = new AtomicInteger(80_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("crowd-cap", 1, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             ParticleBudget budget = new ParticleBudget(ingress.sessions());
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, budget, ignored -> ids.incrementAndGet())) {
            loops.startAll();
            engine.setBudgetPolicy("pets", new SceneBudgetPolicy(2, true));

            // Spawn viewer's own pet plus 4 third-party pets across concentric chunks (0..2)
            SceneSpec.MobNode fox = SceneSpec.MobNode.simple(EntityType.FOX, null);
            SceneHandle ownPet = engine.spawn(world, 8.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(viewerId).withViewRadius(48.0D).withBudgetGroup("pets"));
            SceneHandle nearA = engine.spawn(world, 6.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(UUID.randomUUID()).withViewRadius(48.0D).withBudgetGroup("pets"));
            SceneHandle nearB = engine.spawn(world, 10.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(UUID.randomUUID()).withViewRadius(48.0D).withBudgetGroup("pets"));
            SceneHandle midC = engine.spawn(world, 24.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(UUID.randomUUID()).withViewRadius(48.0D).withBudgetGroup("pets"));
            SceneHandle farD = engine.spawn(world, 40.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(UUID.randomUUID()).withViewRadius(48.0D).withBudgetGroup("pets"));

            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            for (int cx = 0; cx <= 2; cx++) {
                obs.onPlayerChunkSent(viewerId, viewer, null, worldId, cx, 0);
            }
            obs.onPlayerPose(viewerId, viewer, null, worldId, 8.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
            drain(loops, viewerId);

            // Owner's own pet is exempt (+1), plus at most 2 nearest third-party pets (chunk 0)
            assertEquals(1, ownPet.viewerCount());
            assertEquals(1, nearA.viewerCount());
            assertEquals(1, nearB.viewerCount());
            assertEquals(0, midC.viewerCount());
            assertEquals(0, farD.viewerCount());

            // Closing nearA frees 1 quota slot; refresh admits midC (chunk 1 before chunk 2)
            nearA.close();
            engine.refreshViewer(viewerId);
            drain(loops, viewerId);
            assertEquals(1, ownPet.viewerCount());
            assertEquals(1, nearB.viewerCount());
            assertEquals(1, midC.viewerCount());
            assertEquals(0, farD.viewerCount());

            // Walking right next to farD (x=39, >6 blocks closer than nearB at x=10) triggers hysteresis swap
            obs.onPlayerPose(viewerId, viewer, null, worldId, 39.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
            drain(loops, viewerId);
            assertEquals(1, farD.viewerCount());
            assertEquals(0, nearB.viewerCount());

            // Lowering budget cap at runtime to 1 evicts the farthest remaining third-party pet
            engine.setBudgetPolicy("pets", new SceneBudgetPolicy(1, true));
            drain(loops, viewerId);
            assertEquals(1, ownPet.viewerCount());
            assertEquals(1, farD.viewerCount());
            assertEquals(0, midC.viewerCount());
        }
    }

    @Test
    void moveLodPreservesZeroDriftAcrossNearFarLateJoinTransitionAndDetachedNodes() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID ownerId = UUID.randomUUID();
        UUID nearId = UUID.randomUUID();
        UUID farId = UUID.randomUUID();
        UUID lateFarId = UUID.randomUUID();
        Player owner = stubPlayer(ownerId, world);
        Player near = stubPlayer(nearId, world);
        Player far = stubPlayer(farId, world);
        Player lateFar = stubPlayer(lateFarId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger ids = new AtomicInteger(90_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("move-lod", 1, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             ParticleBudget budget = new ParticleBudget(ingress.sessions());
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, budget, ignored -> ids.incrementAndGet())) {
            loops.startAll();
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            // Owner stands far (x=32) to verify owner exemption; near at x=10; far at x=30
            attachViewer(obs, ownerId, owner, worldId, 32.0, 8.0);
            attachViewer(obs, nearId, near, worldId, 10.0, 8.0);
            attachViewer(obs, farId, far, worldId, 30.0, 8.0);
            drain(loops, ownerId, nearId, farId);

            SceneSpec.MobNode fox = SceneSpec.MobNode.simple(EntityType.FOX, null);
            SceneSpec.HitboxNode hitbox = new SceneSpec.HitboxNode(SceneSpec.ZERO_VEC, 0.8F, 0.8F, true, null);
            SceneOptions opts = SceneOptions.DEFAULT
                    .withOwner(ownerId)
                    .withViewRadius(48.0D)
                    .withMoveLod(new SceneMoveLod(12.0D, 4, true));
            SceneHandle handle = engine.spawn(world, 8.0, 64.0, 8.0, 0.0F, 0.0F, List.of(fox, hitbox), opts);
            assertEquals(3, handle.viewerCount());
            handle.moveNode(1, 8.0, 63.5, 8.0);

            delivery.clear();
            // Steps 1..3: owner & near receive every Pos; far receives 0 anchor/detached moves
            for (int step = 1; step <= 3; step++) {
                handle.move(8.0 + step * 0.5, 64.0, 8.0, 0.0F, 0.0F, 0.0F);
                handle.moveNode(1, 8.0 + step * 0.5, 63.5, 8.0);
                if (step == 2) {
                    // Late far viewer spawns mid-interval at x=9.0 -> flagged TIER_FAR_NEEDS_RESYNC
                    attachViewer(obs, lateFarId, lateFar, worldId, 30.0, 8.0);
                    drain(loops, lateFarId);
                }
            }
            assertEquals(6, delivery.packetsFor(ownerId).size());
            assertEquals(6, delivery.packetsFor(nearId).size());
            assertEquals(0, delivery.packetsFor(farId).size());

            // Step 4 triggers far flush: far receives exact cumulative Pos (+2.0 = 8192/4096) + detached resync;
            // lateFar receives absolute Teleport (10.0) so it never overshoots its mid-interval spawn!
            delivery.clear();
            handle.move(10.0, 64.0, 8.0, 0.0F, 0.0F, 0.0F);
            List<Packet<?>> farStep4 = delivery.packetsFor(farId);
            assertEquals(2, farStep4.size());
            ClientboundMoveEntityPacket.Pos farPos = assertInstanceOf(ClientboundMoveEntityPacket.Pos.class, farStep4.get(0));
            VecDeltaCodec farClient = new VecDeltaCodec();
            farClient.setBase(new Vec3(8.0, 64.0, 8.0));
            assertEquals(10.0D, farPos.getPositionDelta().decode(farClient).endPosition().x, 1e-6D);
            assertInstanceOf(ClientboundTeleportEntityPacket.class, farStep4.get(1));

            List<Packet<?>> lateStep4 = delivery.packetsFor(lateFarId);
            ClientboundTeleportEntityPacket lateTp = assertInstanceOf(ClientboundTeleportEntityPacket.class, lateStep4.get(0));
            assertEquals(10.0D, lateTp.change().position().x, 1e-6D);

            // Far-to-near transition mid-interval resyncs immediately without drift
            delivery.clear();
            handle.move(10.5, 64.0, 8.0, 0.0F, 0.0F, 0.0F);
            assertEquals(0, delivery.packetsFor(farId).size());
            obs.onPlayerPose(farId, far, null, worldId, 11.0, 64.0, 8.0, 0.0F, 0.0F, true, true, false);
            handle.move(11.0, 64.0, 8.0, 0.0F, 0.0F, 0.0F);
            ClientboundTeleportEntityPacket transitionTp = assertInstanceOf(
                    ClientboundTeleportEntityPacket.class, delivery.packetsFor(farId).get(0)
            );
            assertEquals(11.0D, transitionTp.change().position().x, 1e-6D);
        }
    }

    @Test
    void sceneEmitParticleAppliesDistanceCullingOwnerElevationAndPerViewerBudget() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID ownerId = UUID.randomUUID();
        UUID nearBystanderId = UUID.randomUUID();
        UUID farBystanderId = UUID.randomUUID();
        Player owner = stubPlayer(ownerId, world);
        Player nearBystander = stubPlayer(nearBystanderId, world);
        Player farBystander = stubPlayer(farBystanderId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger ids = new AtomicInteger(95_000);

        java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong(1L);
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("scene-particle", 1, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             ParticleBudget budget = new ParticleBudget(ingress.sessions(), new ParticleBudget.Config(100, 1, true), clock::get);
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, budget, ignored -> ids.incrementAndGet())) {
            loops.startAll();
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            attachViewer(obs, ownerId, owner, worldId, 9.0, 8.0);
            attachViewer(obs, nearBystanderId, nearBystander, worldId, 12.0, 8.0);
            attachViewer(obs, farBystanderId, farBystander, worldId, 32.0, 8.0);
            drain(loops, ownerId, nearBystanderId, farBystanderId);

            SceneHandle handle = engine.spawn(world, 8.0, 64.0, 8.0, 0, 0,
                    List.of(SceneSpec.MobNode.simple(EntityType.ALLAY, null)),
                    SceneOptions.DEFAULT.withOwner(ownerId).withViewRadius(48.0D));
            assertEquals(3, handle.viewerCount());

            // 1. Distance culling (viewRadius=16 skips farBystander at distance 24) + per-viewer cap (1/bucket)
            delivery.clear();
            ParticleFx.ParticleSpec decorative = ParticleFx.ParticleSpec.of(Particle.HEART)
                    .withViewRadius(16.0D)
                    .withPriority(ParticleBudget.Priority.DECORATIVE);
            handle.emitParticle(decorative, ParticleFx.BurstStyle.SINGLE);
            handle.emitParticle(decorative, ParticleFx.BurstStyle.SINGLE);
            assertEquals(1, delivery.countPackets(ownerId, ClientboundLevelParticlesPacket.class));
            assertEquals(1, delivery.countPackets(nearBystanderId, ClientboundLevelParticlesPacket.class));
            assertEquals(0, delivery.countPackets(farBystanderId, ClientboundLevelParticlesPacket.class));

            // 2. Under BALANCED load (drops DECORATIVE), owner is elevated to IMPORTANT and still sees pet particles
            clock.incrementAndGet();
            budget.updateConfig(new ParticleBudget.Config(100, 10, true));
            budget.setTier(ParticleBudget.LoadTier.BALANCED);
            delivery.clear();
            handle.emitParticle(decorative, ParticleFx.BurstStyle.SINGLE);
            assertEquals(1, delivery.countPackets(ownerId, ClientboundLevelParticlesPacket.class));
            assertEquals(0, delivery.countPackets(nearBystanderId, ClientboundLevelParticlesPacket.class));

            // 3. When zero viewers qualify (all outside particle viewRadius), global budget is refunded cleanly
            clock.incrementAndGet();
            budget.setTier(ParticleBudget.LoadTier.FULL);
            budget.updateConfig(new ParticleBudget.Config(1, 10, true));
            delivery.clear();
            ParticleFx.ParticleSpec tight = new ParticleFx.ParticleSpec(
                    Particle.HEART, null, 4.0D, ParticleBudget.Priority.NORMAL
            );
            handle.emitParticle(30.0, 64.0, 30.0, tight, ParticleFx.BurstStyle.SINGLE);
            assertEquals(0, delivery.countPackets(ownerId, ClientboundLevelParticlesPacket.class));
            handle.emitParticle(8.0, 64.0, 8.0, tight, ParticleFx.BurstStyle.SINGLE);
            assertEquals(1, delivery.countPackets(ownerId, ClientboundLevelParticlesPacket.class));
        }
    }

    @Test
    void lateRegisteredBudgetPolicyResyncsAndEvictsPreExistingVisibleScenes() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID viewerId = UUID.randomUUID();
        Player viewer = stubPlayer(viewerId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger ids = new AtomicInteger(96_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("late-policy", 1, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             ParticleBudget budget = new ParticleBudget(ingress.sessions());
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, budget, ignored -> ids.incrementAndGet())) {
            loops.startAll();
            SceneSpec.MobNode fox = SceneSpec.MobNode.simple(EntityType.FOX, null);
            SceneHandle s1 = engine.spawn(world, 6.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(UUID.randomUUID()).withViewRadius(48.0D).withBudgetGroup("pets"));
            SceneHandle s2 = engine.spawn(world, 10.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(UUID.randomUUID()).withViewRadius(48.0D).withBudgetGroup("pets"));
            SceneHandle s3 = engine.spawn(world, 24.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(UUID.randomUUID()).withViewRadius(48.0D).withBudgetGroup("pets"));
            SceneHandle s4 = engine.spawn(world, 36.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(UUID.randomUUID()).withViewRadius(48.0D).withBudgetGroup("pets"));

            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            for (int cx = 0; cx <= 2; cx++) obs.onPlayerChunkSent(viewerId, viewer, null, worldId, cx, 0);
            obs.onPlayerPose(viewerId, viewer, null, worldId, 8.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
            drain(loops, viewerId);
            assertEquals(1, s1.viewerCount() + s2.viewerCount() + s3.viewerCount() + s4.viewerCount() - 3);

            // Registering policy AFTER scenes already attached must resync quota counts and evict farthest 2
            engine.setBudgetPolicy("pets", new SceneBudgetPolicy(2, true));
            drain(loops, viewerId);
            assertEquals(1, s1.viewerCount());
            assertEquals(1, s2.viewerCount());
            assertEquals(0, s3.viewerCount());
            assertEquals(0, s4.viewerCount());

            // Clearing policy admits all 4 again
            engine.clearBudgetPolicy("pets");
            drain(loops, viewerId);
            assertEquals(4, s1.viewerCount() + s2.viewerCount() + s3.viewerCount() + s4.viewerCount());
        }
    }

    @Test
    void crossShardSwapEvictsRemoteVictimAndSpawnsCloserRemoteCandidate() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger ids = new AtomicInteger(97_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("xshard-swap", 4, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             ParticleBudget budget = new ParticleBudget(ingress.sessions());
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, budget, ignored -> ids.incrementAndGet())) {
            loops.startAll();
            UUID viewerId = uuidForShard(loops, 0);
            UUID victimOwner = uuidForShard(loops, 1);
            UUID candidateOwner = uuidForShard(loops, 2);
            Player viewer = stubPlayer(viewerId, world);
            engine.setBudgetPolicy("pets", new SceneBudgetPolicy(1, true));

            SceneSpec.MobNode fox = SceneSpec.MobNode.simple(EntityType.FOX, null);
            SceneHandle farVictim = engine.spawn(world, 6.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(victimOwner).withViewRadius(48.0D).withBudgetGroup("pets"));
            SceneHandle nearCandidate = engine.spawn(world, 36.0, 64.0, 8.0, 0, 0, List.of(fox),
                    SceneOptions.DEFAULT.withOwner(candidateOwner).withViewRadius(48.0D).withBudgetGroup("pets"));

            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            for (int cx = 0; cx <= 2; cx++) obs.onPlayerChunkSent(viewerId, viewer, null, worldId, cx, 0);
            obs.onPlayerPose(viewerId, viewer, null, worldId, 8.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
            drainAll(loops, viewerId, victimOwner, candidateOwner);
            assertEquals(1, farVictim.viewerCount());
            assertEquals(0, nearCandidate.viewerCount());

            // Move viewer next to remote candidate on shard 2 -> remote victim on shard 1 is evicted AND candidate spawns
            obs.onPlayerPose(viewerId, viewer, null, worldId, 35.0, 64.0, 8.0, 0.0F, 0.0F, true, true, true);
            drainAll(loops, viewerId, victimOwner, candidateOwner);
            assertEquals(0, farVictim.viewerCount());
            assertEquals(1, nearCandidate.viewerCount());
        }
    }

    @Test
    void moveLodSettlesTailFrameOnStopAndZeroFarViewerPathResyncsLateJoiners() throws Exception {
        UUID worldId = UUID.randomUUID();
        World world = stubWorld(worldId);
        UUID ownerId = UUID.randomUUID();
        UUID farId = UUID.randomUUID();
        Player owner = stubPlayer(ownerId, world);
        Player far = stubPlayer(farId, world);
        RecordingDelivery delivery = new RecordingDelivery();
        AtomicInteger ids = new AtomicInteger(98_000);

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("lod-tail", 1, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             ParticleBudget budget = new ParticleBudget(ingress.sessions());
             SceneEngine engine = new SceneEngine(delivery, ingress, spatial, budget, ignored -> ids.incrementAndGet())) {
            loops.startAll();
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            attachViewer(obs, ownerId, owner, worldId, 8.0, 8.0);
            drain(loops, ownerId);

            SceneOptions opts = SceneOptions.DEFAULT
                    .withOwner(ownerId)
                    .withViewRadius(48.0D)
                    .withMoveLod(new SceneMoveLod(12.0D, 4, true));
            SceneHandle handle = engine.spawn(world, 8.0, 64.0, 8.0, 0.0F, 0.0F,
                    List.of(SceneSpec.MobNode.simple(EntityType.FOX, null)), opts);

            // Owner-only moves hit zero-far-viewer fast path
            handle.move(9.0, 64.0, 8.0, 0.0F, 0.0F, 0.0F);
            handle.move(10.0, 64.0, 8.0, 0.0F, 0.0F, 0.0F);
            assertEquals(1, handle.viewerCount());

            // Far viewer joins after owner-only moves -> spawns at x=10.0; 2 steps move to x=11.0, then stop
            attachViewer(obs, farId, far, worldId, 34.0, 8.0);
            drain(loops, farId);
            delivery.clear();
            handle.move(10.5, 64.0, 8.0, 0.0F, 0.0F, 0.0F);
            handle.move(11.0, 64.0, 8.0, 0.0F, 0.0F, 0.0F);
            assertEquals(2, delivery.packetsFor(ownerId).size());
            assertEquals(0, delivery.packetsFor(farId).size());

            // Stationary settle move(samePos) emits 0 redundant packets to owner and flushes exact tail pose to far viewer
            delivery.clear();
            handle.move(11.0, 64.0, 8.0, 0.0F, 0.0F, 0.0F);
            assertEquals(0, delivery.packetsFor(ownerId).size());
            List<Packet<?>> settled = delivery.packetsFor(farId);
            assertEquals(2, settled.size());
            ClientboundTeleportEntityPacket tp = assertInstanceOf(ClientboundTeleportEntityPacket.class, settled.get(0));
            assertEquals(11.0D, tp.change().position().x, 1e-6D);
        }
    }

    private static UUID uuidForShard(ShardedEventLoopGroup loops, int targetIndex) {
        for (int i = 0; i < 10_000; i++) {
            UUID candidate = new UUID(0xB000L + targetIndex, i);
            if (loops.shardFor(candidate).index() == targetIndex) return candidate;
        }
        throw new IllegalStateException("Could not find UUID for shard " + targetIndex);
    }

    private static void drainAll(ShardedEventLoopGroup loops, UUID... playerIds) throws InterruptedException {
        for (int round = 0; round < 4; round++) drain(loops, playerIds);
    }

    private static void attachViewer(
            PlayerPacketObserver obs, UUID id, Player player, UUID worldId, double x, double z
    ) {
        obs.onPlayerChunkSent(id, player, null, worldId, 0, 0);
        obs.onPlayerPose(id, player, null, worldId, x, 64.0, z, 0.0F, 0.0F, true, true, true);
    }

    private static void drain(ShardedEventLoopGroup loops, UUID... playerIds) throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(playerIds.length);
        for (UUID pid : playerIds) loops.executeFor(pid, latch::countDown);
        assertTrue(latch.await(3, TimeUnit.SECONDS));
    }

    private static World stubWorld(UUID uid) {
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> uid;
                    case "getName" -> "test_world";
                    case "getViewDistance" -> 6;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static Player stubPlayer(UUID uid, World world) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "isOnline" -> true;
                    case "getWorld" -> world;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static final class RecordingDelivery extends SceneDelivery {
        private static final Object READY = new Object();
        record Event(UUID playerId, Packet<?> packet) {}

        final List<Event> events = new CopyOnWriteArrayList<>();

        void clear() { events.clear(); }

        List<Packet<?>> packetsFor(UUID playerId) {
            List<Packet<?>> out = new ArrayList<>();
            for (Event e : events) if (e.playerId.equals(playerId)) out.add(e.packet);
            return out;
        }

        int countPackets(UUID playerId, Class<?> type) {
            int count = 0;
            for (Event e : events) if (e.playerId.equals(playerId) && type.isInstance(e.packet)) count++;
            return count;
        }

        @Override @Nullable Object resolveReady(Player player, @Nullable Connection hinted) { return READY; }
        @Override void sendSingle(Player player, Object readyConn, Packet<?> packet) { events.add(new Event(player.getUniqueId(), packet)); }
        @Override void sendBundle(Player player, Object readyConn, List<Packet<? super ClientGamePacketListener>> batch) {
            for (Packet<?> p : batch) events.add(new Event(player.getUniqueId(), p));
        }
        @Override void broadcastSingle(Collection<SceneViewerState.ViewerEntry> viewers, Packet<? super ClientGamePacketListener> packet, boolean localized) {
            for (SceneViewerState.ViewerEntry v : viewers) events.add(new Event(v.playerId(), packet));
        }
        @Override void broadcastBundle(Collection<SceneViewerState.ViewerEntry> viewers, List<Packet<? super ClientGamePacketListener>> batch, boolean localized) {
            for (SceneViewerState.ViewerEntry v : viewers) for (Packet<?> p : batch) events.add(new Event(v.playerId(), p));
        }
        @Override void runInFrame(Runnable work) { work.run(); }
    }
}
