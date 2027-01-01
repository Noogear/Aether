package com.aether.engine.particle;

import ca.spottedleaf.moonrise.common.util.SimpleThreadUnsafeRandom;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FastTrig;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;

import java.util.ArrayList;
import java.util.List;

/**
 * Package-private particle geometry kernels:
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
        double step = (Math.PI * 2.0D) / points;
        double cosStep = Math.cos(step);
        double sinStep = Math.sin(step);
        double rx = ringRadius;
        double rz = 0.0D;
        for (int i = 0; i < points; i++) {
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
        int last = steps - 1;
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
        SimpleThreadUnsafeRandom rng = new SimpleThreadUnsafeRandom(seed);
        for (int i = 0; i < points; i++) {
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
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(points);
        emitRingPoints(cx, cy, cz, ringRadius, points, (x, y, z) ->
                batch.add(singlePointPacket(options, longDist, x, y, z)));
        return batch;
    }

    static List<Packet<? super ClientGamePacketListener>> buildLinePackets(
            double fromX, double fromY, double fromZ,
            double toX, double toY, double toZ,
            int steps, ParticleOptions options, boolean longDist
    ) {
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(steps);
        emitLinePoints(fromX, fromY, fromZ, toX, toY, toZ, steps, (x, y, z) ->
                batch.add(singlePointPacket(options, longDist, x, y, z)));
        return batch;
    }

    static List<Packet<? super ClientGamePacketListener>> buildCloudPackets(
            double cx, double cy, double cz, double radius, int points, long seed,
            ParticleOptions options, boolean longDist
    ) {
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(points);
        emitSphereCloudPoints(cx, cy, cz, radius, points, seed, (x, y, z) ->
                batch.add(singlePointPacket(options, longDist, x, y, z)));
        return batch;
    }

    static void emitParametricPoints(
            ParametricParticleSpec.Frame frame, int points, ParametricParticleSpec spec, PointConsumer out
    ) {
        double inv = spec.closedLoop()
                ? 1.0D / points
                : (points <= 1 ? 0.0D : 1.0D / (points - 1));
        double yaw = frame.yawRadians();
        boolean rotate = yaw != 0.0D;
        double cosY = rotate ? FastTrig.cos(yaw) : 1.0D;
        double sinY = rotate ? FastTrig.sin(yaw) : 0.0D;
        CompiledFormula fx = spec.x();
        CompiledFormula fy = spec.y();
        CompiledFormula fz = spec.z();
        double t = frame.time();
        double n = points;
        double r = frame.scale();
        double cx = frame.cx();
        double cy = frame.cy();
        double cz = frame.cz();
        for (int i = 0; i < points; i++) {
            double p = i * inv;
            double lx = fx.evaluate(t, p, i, n, r);
            double ly = fy.evaluate(t, p, i, n, r);
            double lz = fz.evaluate(t, p, i, n, r);
            if (!Double.isFinite(lx) || !Double.isFinite(ly) || !Double.isFinite(lz)) {
                continue;
            }
            double rx = rotate ? lx * cosY - lz * sinY : lx;
            double rz = rotate ? lx * sinY + lz * cosY : lz;
            out.accept(cx + rx, cy + ly, cz + rz);
        }
    }

    static List<Packet<? super ClientGamePacketListener>> buildParametricPackets(
            ParametricParticleSpec.Frame frame, int points, ParametricParticleSpec spec,
            ParticleOptions options, boolean longDist
    ) {
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(points);
        emitParametricPoints(frame, points, spec, (x, y, z) ->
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

    static double requireRingRadius(double viewRadius, double ringRadius, int points) {
        requireNonNegativeFinite(ringRadius, "ringRadius");
        requireMinInt(points, 3, "points");
        return Math.max(viewRadius, ringRadius + 16.0D);
    }

    static double requireCloudRadius(double viewRadius, double radius, int points) {
        requireNonNegativeFinite(radius, "radius");
        requireMinInt(points, 1, "points");
        return Math.max(viewRadius, radius + 16.0D);
    }

    static double requireLineRadius(
            double viewRadius, double fx, double fy, double fz, double tx, double ty, double tz, int steps
    ) {
        requireMinInt(steps, 2, "steps");
        return viewRadius + distance3d(fx, fy, fz, tx, ty, tz) * 0.5D;
    }

    static void requireFinite(float value, String name) {
        if (!Float.isFinite(value)) throw new IllegalArgumentException(name + " must be finite: " + value);
    }

    static double requireFiniteDouble(double value, String name) {
        if (!Double.isFinite(value)) throw new IllegalArgumentException(name + " must be finite: " + value);
        return value;
    }

    static double requireMinDouble(double value, double min, String name) {
        if (!Double.isFinite(value) || value < min) {
            throw new IllegalArgumentException(name + " must be finite and >= " + min + ": " + value);
        }
        return value;
    }

    static void requireNonNegativeFinite(double value, String name) {
        requireMinDouble(value, 0.0D, name);
    }

    static void requireMinInt(int value, int min, String name) {
        if (value < min) throw new IllegalArgumentException(name + " must be >= " + min + ": " + value);
    }
}
