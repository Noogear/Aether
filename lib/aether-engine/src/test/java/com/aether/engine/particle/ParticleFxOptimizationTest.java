package com.aether.engine.particle;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.protocol.ProtocolIngress;
import net.minecraft.SharedConstants;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.server.Bootstrap;
import org.bukkit.Particle;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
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
        ParticleFx.ParticleSpec close = new ParticleFx.ParticleSpec(Particle.FLAME, null, 2.0D);

        assertEquals(heart1, heart2);
        assertEquals(heart1.hashCode(), heart2.hashCode());
        assertSame(heart1.resolveOptions(), heart2.resolveOptions());
        assertEquals(ParticleFx.DEFAULT_RADIUS, heart1.viewRadius(), 0.0D);
        assertTrue(heart1.isLongDistance());
        assertEquals(4.0D, close.viewRadius(), 0.0D);
        assertFalse(close.isLongDistance());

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
    void bakedParticleShapesPreserveGeometryMetadataAndCloseIdempotently() {
        try (ShardedEventLoopGroup loops = new ShardedEventLoopGroup("pfx-bake", 2, null, ex -> {
            throw new AssertionError(ex);
        }); ProtocolIngress ingress = new ProtocolIngress(loops)) {
            PacketTransport transport = new PacketTransport(loops, ingress);
            ParticleFx fx = new ParticleFx(transport);
            ParticleFx.ParticleSpec flame = ParticleFx.ParticleSpec.of(Particle.FLAME).prewarm();

            try (BakedParticleShape ring = fx.bakeRing(10.0D, 70.0D, -5.0D, 4.0D, 24, flame);
                 BakedParticleShape line = fx.bakeLine(0.0D, 64.0D, 0.0D, 10.0D, 64.0D, 0.0D, 11, flame);
                 BakedParticleShape cloud = fx.bakeJitterCloud(0.0D, 80.0D, 0.0D, 3.0D, 18, 99L, flame)) {
                assertEquals(24, ring.pointCount());
                assertEquals(10.0D, ring.centerX(), 0.0D);
                assertEquals(36.0D, ring.viewRadius(), 0.0D);
                assertFalse(ring.isClosed());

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
}
