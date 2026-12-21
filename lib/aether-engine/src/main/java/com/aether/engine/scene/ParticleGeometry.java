package com.aether.engine.scene;

import ca.spottedleaf.moonrise.common.util.SimpleThreadUnsafeRandom;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;

import java.util.ArrayList;
import java.util.List;

/**
 * Package-private high-speed particle geometry kernels:
 * <ul>
 *   <li>Rotation-recurrence horizontal ring (re-anchored every 256 points to prevent floating drift)</li>
 *   <li>Incremental-addition linear beam (exact endpoint snapping, zero per-step multiplication)</li>
 *   <li>XY-early-reject uniform sphere cloud using Moonrise {@link SimpleThreadUnsafeRandom}</li>
 * </ul>
 */
final class ParticleGeometry {

    private static final int RING_REANCHOR_MASK = 255;

    @FunctionalInterface
    interface PointConsumer {
        void accept(double x, double y, double z);
    }

    private ParticleGeometry() {}

    static void emitRingPoints(
            double cx, double cy, double cz, double ringRadius, int points, PointConsumer out
    ) {
        int safePoints = Math.max(3, points);
        double step = (Math.PI * 2.0D) / safePoints;
        double cosStep = Math.cos(step);
        double sinStep = Math.sin(step);
        double rx = ringRadius;
        double rz = 0.0D;
        for (int i = 0; i < safePoints; i++) {
            out.accept(cx + rx, cy, cz + rz);
            if ((i & RING_REANCHOR_MASK) == RING_REANCHOR_MASK) {
                double nextAngle = (i + 1) * step;
                rx = Math.cos(nextAngle) * ringRadius;
                rz = Math.sin(nextAngle) * ringRadius;
            } else {
                double nextRx = rx * cosStep - rz * sinStep;
                double nextRz = rx * sinStep + rz * cosStep;
                rx = nextRx;
                rz = nextRz;
            }
        }
    }

    static void emitLinePoints(
            double fromX, double fromY, double fromZ,
            double toX, double toY, double toZ,
            int steps, PointConsumer out
    ) {
        int safeSteps = Math.max(2, steps);
        int last = safeSteps - 1;
        double inv = 1.0D / last;
        double stepX = (toX - fromX) * inv;
        double stepY = (toY - fromY) * inv;
        double stepZ = (toZ - fromZ) * inv;
        double px = fromX;
        double py = fromY;
        double pz = fromZ;
        for (int i = 0; i < last; i++) {
            out.accept(px, py, pz);
            px += stepX;
            py += stepY;
            pz += stepZ;
        }
        out.accept(toX, toY, toZ);
    }

    static void emitSphereCloudPoints(
            double cx, double cy, double cz, double radius, int points, long seed, PointConsumer out
    ) {
        int safePoints = Math.max(1, points);
        SimpleThreadUnsafeRandom rng = new SimpleThreadUnsafeRandom(seed);
        for (int i = 0; i < safePoints; i++) {
            double dx, dy, dz;
            while (true) {
                dx = rng.nextDouble() * 2.0D - 1.0D;
                dy = rng.nextDouble() * 2.0D - 1.0D;
                double xySq = dx * dx + dy * dy;
                if (xySq > 1.0D) continue;
                dz = rng.nextDouble() * 2.0D - 1.0D;
                if (xySq + dz * dz <= 1.0D) break;
            }
            out.accept(cx + dx * radius, cy + dy * radius, cz + dz * radius);
        }
    }

    static List<Packet<? super ClientGamePacketListener>> buildRingPackets(
            double cx, double cy, double cz, double ringRadius, int points,
            ParticleOptions options, boolean longDist
    ) {
        int safePoints = Math.max(3, points);
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(safePoints);
        emitRingPoints(cx, cy, cz, ringRadius, safePoints, (x, y, z) ->
                batch.add(singlePointPacket(options, longDist, x, y, z)));
        return batch;
    }

    static List<Packet<? super ClientGamePacketListener>> buildLinePackets(
            double fromX, double fromY, double fromZ,
            double toX, double toY, double toZ,
            int steps, ParticleOptions options, boolean longDist
    ) {
        int safeSteps = Math.max(2, steps);
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(safeSteps);
        emitLinePoints(fromX, fromY, fromZ, toX, toY, toZ, safeSteps, (x, y, z) ->
                batch.add(singlePointPacket(options, longDist, x, y, z)));
        return batch;
    }

    static List<Packet<? super ClientGamePacketListener>> buildCloudPackets(
            double cx, double cy, double cz, double radius, int points, long seed,
            ParticleOptions options, boolean longDist
    ) {
        int safePoints = Math.max(1, points);
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(safePoints);
        emitSphereCloudPoints(cx, cy, cz, radius, safePoints, seed, (x, y, z) ->
                batch.add(singlePointPacket(options, longDist, x, y, z)));
        return batch;
    }

    static ClientboundLevelParticlesPacket singlePointPacket(
            ParticleOptions options, boolean longDist, double x, double y, double z
    ) {
        return new ClientboundLevelParticlesPacket(
                options, longDist, false, x, y, z, 0.0F, 0.0F, 0.0F, 0.0F, 1
        );
    }

    static double distance3d(
            double x1, double y1, double z1, double x2, double y2, double z2
    ) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double dz = z2 - z1;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
