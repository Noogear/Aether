package com.aether.engine.particle;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.core.math.FastTrig;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.spatial.PlayerSpatialService;
import net.minecraft.SharedConstants;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.server.Bootstrap;
import org.bukkit.Particle;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ParticleGeometry} mathematical precision, {@link ParticleFx.ParticleSpec} O(1) ordinal cache,
 * {@link ParticleFx.LodPolicy} tier calculation, and {@link BakedParticleShape} lifecycle contracts.
 */
final class ParticleFxOptimizationTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void ringRotationRecurrenceMatchesExactTrigonometryAcrossReanchorBoundaries() {
        int[] sizes = {3, 16, 64, 256, 700};
        double cx = 12.5D, cy = 70.25D, cz = -44.75D, radius = 6.5D;
        for (int n : sizes) {
            List<double[]> generated = new ArrayList<>(n);
            ParticleGeometry.emitRingPoints(cx, cy, cz, radius, n, (x, y, z) -> generated.add(new double[]{x, y, z}));
            assertEquals(n, generated.size());
            double step = (Math.PI * 2.0D) / n;
            for (int i = 0; i < n; i++) {
                double expectedX = cx + Math.cos(i * step) * radius;
                double expectedZ = cz + Math.sin(i * step) * radius;
                double[] p = generated.get(i);
                assertEquals(expectedX, p[0], 1e-11D, "ring X mismatch at n=" + n + ", i=" + i);
                assertEquals(cy, p[1], 0.0D);
                assertEquals(expectedZ, p[2], 1e-11D, "ring Z mismatch at n=" + n + ", i=" + i);
            }
        }
    }

    @Test
    void lineIncrementalSteppingMatchesLinearInterpolationAndSnapsEndpoints() {
        double fx = -10.25D, fy = 64.0D, fz = 33.5D;
        double tx = 25.75D, ty = 82.0D, tz = -14.5D;
        int steps = 37;
        List<double[]> points = new ArrayList<>(steps);
        ParticleGeometry.emitLinePoints(fx, fy, fz, tx, ty, tz, steps, (x, y, z) -> points.add(new double[]{x, y, z}));
        assertEquals(steps, points.size());

        assertEquals(fx, points.get(0)[0], 0.0D);
        assertEquals(fy, points.get(0)[1], 0.0D);
        assertEquals(fz, points.get(0)[2], 0.0D);
        assertEquals(tx, points.get(steps - 1)[0], 0.0D);
        assertEquals(ty, points.get(steps - 1)[1], 0.0D);
        assertEquals(tz, points.get(steps - 1)[2], 0.0D);

        double inv = 1.0D / (steps - 1);
        for (int i = 0; i < steps; i++) {
            double t = i * inv;
            assertEquals(fx + (tx - fx) * t, points.get(i)[0], 1e-11D);
            assertEquals(fy + (ty - fy) * t, points.get(i)[1], 1e-11D);
            assertEquals(fz + (tz - fz) * t, points.get(i)[2], 1e-11D);
        }
    }

    @Test
    void sphereCloudEarlyRejectIsDeterministicAndStrictlyWithinRadius() {
        double cx = 5.0D, cy = 100.0D, cz = -8.0D, radius = 3.5D;
        List<double[]> run1 = new ArrayList<>(1000);
        List<double[]> run2 = new ArrayList<>(1000);
        List<double[]> otherSeed = new ArrayList<>(16);

        ParticleGeometry.emitSphereCloudPoints(cx, cy, cz, radius, 1000, 0xCAFEBABEL, (x, y, z) -> run1.add(new double[]{x, y, z}));
        ParticleGeometry.emitSphereCloudPoints(cx, cy, cz, radius, 1000, 0xCAFEBABEL, (x, y, z) -> run2.add(new double[]{x, y, z}));
        ParticleGeometry.emitSphereCloudPoints(cx, cy, cz, radius, 16, 0x12345678L, (x, y, z) -> otherSeed.add(new double[]{x, y, z}));

        assertEquals(1000, run1.size());
        double maxSq = radius * radius + 1e-11D;
        for (int i = 0; i < 1000; i++) {
            double[] a = run1.get(i);
            double[] b = run2.get(i);
            assertEquals(a[0], b[0], 0.0D);
            assertEquals(a[1], b[1], 0.0D);
            assertEquals(a[2], b[2], 0.0D);
            double dx = a[0] - cx, dy = a[1] - cy, dz = a[2] - cz;
            assertTrue(dx * dx + dy * dy + dz * dz <= maxSq, "Point outside sphere at index " + i);
        }
        assertNotEquals(run1.get(0)[0], otherSeed.get(0)[0]);
    }

    @Test
    void particleSpecCachesSimpleOptionsInOrdinalTableAndBuildsPackets() {
        ParticleFx.ParticleSpec heart1 = ParticleFx.ParticleSpec.of(Particle.HEART).prewarm();
        ParticleFx.ParticleSpec heart2 = ParticleFx.ParticleSpec.of(Particle.HEART);
        ParticleFx.ParticleSpec close = new ParticleFx.ParticleSpec(Particle.FLAME, null, 4.0D);

        assertEquals(heart1, heart2);
        assertEquals(heart1.hashCode(), heart2.hashCode());
        assertSame(heart1.resolveOptions(), heart2.resolveOptions());
        assertEquals(ParticleFx.DEFAULT_RADIUS, heart1.viewRadius(), 0.0D);
        assertTrue(heart1.isLongDistance());
        assertEquals(4.0D, close.viewRadius(), 0.0D);
        assertFalse(close.isLongDistance());
        assertThrows(IllegalArgumentException.class, () -> new ParticleFx.ParticleSpec(Particle.FLAME, null, 2.0D));
        assertThrows(IllegalArgumentException.class, () -> new ParticleFx.ParticleSpec(Particle.FLAME, null, Double.NaN));

        ParticleOptions opts = heart1.resolveOptions();
        List<Packet<? super ClientGamePacketListener>> ringPkts =
                ParticleGeometry.buildRingPackets(0, 64, 0, 2.0D, 12, opts, false);
        assertEquals(12, ringPkts.size());
        ClientboundLevelParticlesPacket first = (ClientboundLevelParticlesPacket) ringPkts.get(0);
        assertEquals(2.0D, first.x(), 1e-12D);
        assertEquals(64.0D, first.y(), 0.0D);
        assertEquals(0.0D, first.z(), 1e-12D);
    }

    @Test
    void lodPolicyComputesTierPointCountsAndEnforcesMinimums() {
        ParticleFx.LodPolicy lod = ParticleFx.LodPolicy.DEFAULT;
        assertEquals(64, lod.pointsForDistanceSq(64, 10.0D * 10.0D));
        assertEquals(32, lod.pointsForDistanceSq(64, 24.0D * 24.0D));
        assertEquals(16, lod.pointsForDistanceSq(64, 40.0D * 40.0D));

        // Enforces minPoints floor on low base counts
        assertEquals(4, lod.pointsForDistanceSq(6, 40.0D * 40.0D));
    }

    @Test
    void bakedParticleShapesPreserveGeometryMetadataAndCloseIdempotently() throws Exception {
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             ParticleBudget budget = new ParticleBudget(ingress.sessions())) {
            PacketTransport transport = new PacketTransport(loops, ingress);
            ParticleFx fx = new ParticleFx(transport, spatial, budget);
            ParticleFx.ParticleSpec flame = ParticleFx.ParticleSpec.of(Particle.FLAME).prewarm();

            // Count=0 directional velocity / note-hue BurstStyle is preserved
            ParticleFx.BurstStyle directional = new ParticleFx.BurstStyle(0, 0.2F, 0.5F, -0.1F, 1.0F);
            assertEquals(0, directional.count());
            assertThrows(IllegalArgumentException.class, () -> new ParticleFx.BurstStyle(-5, 0, 0, 0, 0));
            assertThrows(IllegalArgumentException.class, () -> new ParticleFx.BurstStyle(1, Float.NaN, 0, 0, 0));
            assertThrows(IllegalArgumentException.class, () -> new ParticleFx.LodPolicy(Double.NaN, 32.0D, 2, 4, 4));
            assertThrows(IllegalArgumentException.class, () -> new ParticleFx.LodPolicy(20.0D, 10.0D, 2, 4, 4));
            assertThrows(IllegalArgumentException.class, () -> new ParticleFx.LodPolicy(16.0D, 32.0D, 4, 2, 4));

            // 3D spatial viewer discovery respects vertical distance and viewerFilter off-main
            UUID worldId = UUID.randomUUID();
            UUID nearId = UUID.randomUUID();
            UUID highId = UUID.randomUUID();
            Player nearPlayer = stubPlayer(nearId);
            Player highPlayer = stubPlayer(highId);
            PlayerPacketObserver obs = spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver();
            obs.onPlayerPose(nearId, nearPlayer, null, worldId, 10.0, 70.0, -5.0, 0.0F, 0.0F, true, true, false);
            obs.onPlayerPose(highId, highPlayer, null, worldId, 10.0, 120.0, -5.0, 0.0F, 0.0F, true, true, false);

            List<UUID> discovered = new ArrayList<>();
            spatial.sessions().requireCapability(SpatialTrackAccess.class).forEachTrackedIn3DRadius(
                    worldId, 10.0, 70.0, -5.0, 20.0D, (pid, p, conn, distSq) -> discovered.add(pid)
            );
            assertEquals(List.of(nearId), discovered);

            // Async shard-offloaded dispatch executes strictly on an engine shard with 0 main-thread work
            AtomicInteger filterCalls = new AtomicInteger();
            CountDownLatch asyncDone = new CountDownLatch(1);
            fx.burstAsync(worldId, 10.0, 70.0, -5.0, flame, directional, p -> {
                if (loops.currentShard() != null) filterCalls.incrementAndGet();
                asyncDone.countDown();
                return false;
            });
            assertTrue(asyncDone.await(3, TimeUnit.SECONDS));
            assertEquals(1, filterCalls.get());

            try (BakedParticleShape ring = fx.bakeRing(10.0D, 70.0D, -5.0D, 4.0D, 24, flame);
                 BakedParticleShape line = fx.bakeLine(0.0D, 64.0D, 0.0D, 10.0D, 64.0D, 0.0D, 11, flame);
                 BakedParticleShape cloud = fx.bakeJitterCloud(0.0D, 80.0D, 0.0D, 3.0D, 18, 99L, flame)) {
                assertEquals(24, ring.pointCount());
                assertEquals(10.0D, ring.centerX(), 0.0D);
                assertEquals(36.0D, ring.viewRadius(), 0.0D);
                assertFalse(ring.isClosed());

                CountDownLatch bakedAsync = new CountDownLatch(1);
                ring.emitAsync(worldId, p -> {
                    bakedAsync.countDown();
                    return false;
                });
                assertTrue(bakedAsync.await(3, TimeUnit.SECONDS));

                assertEquals(11, line.pointCount());
                assertEquals(5.0D, line.centerX(), 0.0D);
                assertEquals(41.0D, line.viewRadius(), 1e-9D);

                assertEquals(18, cloud.pointCount());
                cloud.close();
                cloud.close(); // idempotent
                assertTrue(cloud.isClosed());
            }
        }
    }

    @Test
    void parametricTrajectorySupportsFastTrigYawRotationYamlCodecAndAsyncBaking() throws Exception {
        ParametricParticleSpec orbit = ParametricParticleSpec.compile(
                "fcos(p * tau + t) * r", "p * 0.5", "fsin(p * tau + t) * r", 6.0D, true
        );
        ParametricParticleSpec.Frame frame = ParametricParticleSpec.Frame.at(10.0D, 64.0D, -5.0D, 0.25D, 2.0D);
        List<double[]> loopPoints = new ArrayList<>();
        ParticleGeometry.emitParametricPoints(frame, 8, orbit, (x, y, z) -> loopPoints.add(new double[]{x, y, z}));
        assertEquals(8, loopPoints.size());
        for (int i = 0; i < 8; i++) {
            double p = i / 8.0D;
            double angle = p * Math.PI * 2.0D + 0.25D;
            assertEquals(10.0D + FastTrig.cos(angle) * 2.0D, loopPoints.get(i)[0], 1e-12D);
            assertEquals(64.0D + p * 0.5D, loopPoints.get(i)[1], 1e-12D);
            assertEquals(-5.0D + FastTrig.sin(angle) * 2.0D, loopPoints.get(i)[2], 1e-12D);
        }

        ParametricParticleSpec line = ParametricParticleSpec.compile("p * 2", "0", "0", 3.0D, false);
        ParametricParticleSpec.Frame rotated = ParametricParticleSpec.Frame.oriented(
                0.0D, 70.0D, 0.0D, Math.PI * 0.5D, 0.0D, 1.0D
        );
        List<double[]> openPoints = new ArrayList<>();
        ParticleGeometry.emitParametricPoints(rotated, 3, line, (x, y, z) -> openPoints.add(new double[]{x, y, z}));
        assertEquals(3, openPoints.size());
        assertEquals(0.0D, openPoints.get(2)[0], 1e-3D);
        assertEquals(2.0D, openPoints.get(2)[2], 1e-3D);

        assertThrows(IllegalArgumentException.class, () -> ParametricParticleSpec.compile("bad_var + 1", "0", "0"));

        ConfigDiagnostics okDiag = new ConfigDiagnostics();
        ParametricParticleSpec decoded = ParametricParticleSpec.codec()
                .decode(YamlLoader.parseString("x: \"fcos(p * tau) * r\"\nz: \"fsin(p * tau) * r\"\nmax-extent: 5.0\nclosed-loop: true"), okDiag);
        assertFalse(okDiag.hasErrors(), okDiag::formatReport);
        assertNotNull(decoded);
        assertTrue(decoded.closedLoop());

        ConfigDiagnostics badDiag = new ConfigDiagnostics();
        assertNull(ParametricParticleSpec.codec().decode(YamlLoader.parseString("x: \"foo + 1\""), badDiag));
        assertTrue(badDiag.hasErrors());

        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             ParticleBudget budget = new ParticleBudget(ingress.sessions())) {
            ParticleFx fx = new ParticleFx(new PacketTransport(loops, ingress), spatial, budget);
            ParticleFx.ParticleSpec flame = ParticleFx.ParticleSpec.of(Particle.FLAME).prewarm();
            UUID worldId = UUID.randomUUID();
            UUID viewerId = UUID.randomUUID();
            spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver()
                    .onPlayerPose(viewerId, stubPlayer(viewerId), null, worldId, 10.0, 64.0, -5.0, 0.0F, 0.0F, true, true, false);

            CountDownLatch asyncLatch = new CountDownLatch(2);
            fx.parametricAsync(worldId, frame, 12, orbit, flame, p -> {
                asyncLatch.countDown();
                return false;
            });
            fx.parametricLodAsync(worldId, frame, 12, orbit, flame, ParticleFx.LodPolicy.DEFAULT, p -> {
                asyncLatch.countDown();
                return false;
            });
            assertTrue(asyncLatch.await(3, TimeUnit.SECONDS));

            try (BakedParticleShape baked = fx.bakeParametric(frame, 10, orbit, flame)) {
                assertEquals(10, baked.pointCount());
                assertEquals(36.0D, baked.viewRadius(), 0.0D);
            }
        }
    }

    @Test
    void particleBatchCoalescesRingLinesAndBurstsIntoSingleShardScanAndScalesUnderBudget() throws Exception {
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 2, ex -> {
            throw new AssertionError(ex);
        }); ProtocolPipeline ingress = new ProtocolPipeline(loops, SessionRegistry.forStandalone());
             PlayerSpatialService spatial = new PlayerSpatialService(ingress);
             ParticleBudget budget = new ParticleBudget(ingress.sessions())) {
            ParticleFx fx = new ParticleFx(new PacketTransport(loops, ingress), spatial, budget);
            ParticleFx.ParticleSpec flame = ParticleFx.ParticleSpec.of(Particle.FLAME).prewarm();
            UUID worldId = UUID.randomUUID();
            UUID viewerId = UUID.randomUUID();
            spatial.sessions().requireCapability(SpatialTrackAccess.class).packetObserver()
                    .onPlayerPose(viewerId, stubPlayer(viewerId), null, worldId, 8.0, 64.0, 8.0, 0.0F, 0.0F, true, true, false);

            var filterCalls = new java.util.concurrent.atomic.AtomicInteger();
            CountDownLatch batchDone = new CountDownLatch(1);
            ParticleBatch batch = fx.batch(worldId, 8.5, 65.0, 8.5, flame, p -> {
                filterCalls.incrementAndGet();
                batchDone.countDown();
                return false;
            });
            batch.ring(8.5, 65.0, 8.5, 0.72D, 6)
                    .line(8.5, 65.0, 8.5, 10.5, 65.0, 8.5, 4)
                    .burst(10.5, 65.1, 8.5, ParticleFx.BurstStyle.SINGLE)
                    .line(8.5, 65.0, 8.5, 6.5, 65.0, 8.5, 4)
                    .burst(6.5, 65.1, 8.5, ParticleFx.BurstStyle.SINGLE);
            assertEquals(5, batch.opCount());
            assertEquals(16, batch.packetCount());

            batch.sendAsync();
            assertTrue(batchDone.await(3, TimeUnit.SECONDS));
            assertEquals(1, filterCalls.get(), "All 5 ops should share a single spatial scan");
        }
    }

    private static Player stubPlayer(UUID uid) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> uid;
                    case "isOnline" -> true;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
