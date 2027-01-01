package com.aether.engine.particle;

import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Composable particle batch sharing a single engine-shard hop, a single spatial viewer query,
 * and a single batched packet broadcast across multiple rings, beams, and bursts. Builder
 * calls are single-caller; {@link #sendAsync()} captures an immutable snapshot for shard execution.
 */
public final class ParticleBatch {

    private sealed interface Op {
        int packetCount();
        double maxDistanceFrom(double ax, double ay, double az);
        void emit(
                List<Packet<? super ClientGamePacketListener>> out,
                ParticleOptions options, boolean longDist, int budgetCap
        );
    }

    private record RingOp(double cx, double cy, double cz, double radius, int points) implements Op {
        @Override public int packetCount() { return points; }

        @Override public double maxDistanceFrom(double ax, double ay, double az) {
            return ParticleGeometry.distance3d(ax, ay, az, cx, cy, cz) + radius;
        }

        @Override public void emit(
                List<Packet<? super ClientGamePacketListener>> out,
                ParticleOptions options, boolean longDist, int budgetCap
        ) {
            int count = Math.min(points, budgetCap);
            if (count <= 0) return;
            ParticleGeometry.emitRingPoints(cx, cy, cz, radius, count, (x, y, z) ->
                    out.add(ParticleGeometry.singlePointPacket(options, longDist, x, y, z)));
        }
    }

    private record LineOp(
            double fx, double fy, double fz, double tx, double ty, double tz, int steps
    ) implements Op {
        @Override public int packetCount() { return steps; }

        @Override public double maxDistanceFrom(double ax, double ay, double az) {
            return Math.max(
                    ParticleGeometry.distance3d(ax, ay, az, fx, fy, fz),
                    ParticleGeometry.distance3d(ax, ay, az, tx, ty, tz)
            );
        }

        @Override public void emit(
                List<Packet<? super ClientGamePacketListener>> out,
                ParticleOptions options, boolean longDist, int budgetCap
        ) {
            int count = Math.min(steps, budgetCap);
            if (count <= 0) return;
            if (count == 1) {
                out.add(ParticleGeometry.singlePointPacket(
                        options, longDist, (fx + tx) * 0.5D, (fy + ty) * 0.5D, (fz + tz) * 0.5D
                ));
                return;
            }
            ParticleGeometry.emitLinePoints(fx, fy, fz, tx, ty, tz, count, (x, y, z) ->
                    out.add(ParticleGeometry.singlePointPacket(options, longDist, x, y, z)));
        }
    }

    private record BurstOp(double x, double y, double z, ParticleFx.BurstStyle style) implements Op {
        @Override public int packetCount() { return 1; }

        @Override public double maxDistanceFrom(double ax, double ay, double az) {
            return ParticleGeometry.distance3d(ax, ay, az, x, y, z);
        }

        @Override public void emit(
                List<Packet<? super ClientGamePacketListener>> out,
                ParticleOptions options, boolean longDist, int budgetCap
        ) {
            if (budgetCap <= 0) return;
            out.add(ParticleFx.buildBurstPacket(x, y, z, options, longDist, style));
        }
    }

    private final ParticleDispatcher.Env env;
    private final UUID worldId;
    private final double anchorX;
    private final double anchorY;
    private final double anchorZ;
    private final ParticleFx.ParticleSpec spec;
    private final @Nullable Predicate<Player> viewerFilter;
    private final List<Op> ops = new ArrayList<>(8);
    private int totalPackets;
    private double maxExtent;

    ParticleBatch(
            ParticleDispatcher.Env env, UUID worldId,
            double anchorX, double anchorY, double anchorZ,
            ParticleFx.ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        this.env = env;
        this.worldId = Objects.requireNonNull(worldId, "worldId");
        this.anchorX = ParticleGeometry.requireFiniteDouble(anchorX, "anchorX");
        this.anchorY = ParticleGeometry.requireFiniteDouble(anchorY, "anchorY");
        this.anchorZ = ParticleGeometry.requireFiniteDouble(anchorZ, "anchorZ");
        this.spec = Objects.requireNonNull(spec, "spec");
        this.viewerFilter = viewerFilter;
    }

    public ParticleBatch ring(double cx, double cy, double cz, double ringRadius, int points) {
        ParticleGeometry.requireRingRadius(spec.viewRadius(), ringRadius, points);
        addOp(new RingOp(
                ParticleGeometry.requireFiniteDouble(cx, "cx"),
                ParticleGeometry.requireFiniteDouble(cy, "cy"),
                ParticleGeometry.requireFiniteDouble(cz, "cz"),
                ringRadius, points
        ));
        return this;
    }

    public ParticleBatch line(double fx, double fy, double fz, double tx, double ty, double tz, int steps) {
        ParticleGeometry.requireLineRadius(
                spec.viewRadius(),
                ParticleGeometry.requireFiniteDouble(fx, "fx"),
                ParticleGeometry.requireFiniteDouble(fy, "fy"),
                ParticleGeometry.requireFiniteDouble(fz, "fz"),
                ParticleGeometry.requireFiniteDouble(tx, "tx"),
                ParticleGeometry.requireFiniteDouble(ty, "ty"),
                ParticleGeometry.requireFiniteDouble(tz, "tz"),
                steps
        );
        addOp(new LineOp(fx, fy, fz, tx, ty, tz, steps));
        return this;
    }

    public ParticleBatch burst(double x, double y, double z, ParticleFx.BurstStyle style) {
        Objects.requireNonNull(style, "style");
        addOp(new BurstOp(
                ParticleGeometry.requireFiniteDouble(x, "x"),
                ParticleGeometry.requireFiniteDouble(y, "y"),
                ParticleGeometry.requireFiniteDouble(z, "z"),
                style
        ));
        return this;
    }

    public int opCount() { return ops.size(); }

    public int packetCount() { return totalPackets; }

    /** Emits all queued operations synchronously on the caller thread with a single viewer scan. */
    public int send() {
        if (ops.isEmpty()) return 0;
        return emitPrepared(List.copyOf(ops), spec.resolveOptions(), totalPackets, spec.viewRadius() + maxExtent);
    }

    /** Offloads viewer discovery, geometry building, and fan-out onto one engine shard. */
    public void sendAsync() {
        if (ops.isEmpty()) return;
        List<Op> frozen = List.copyOf(ops);
        ParticleOptions opts = spec.resolveOptions();
        int full = totalPackets;
        double radius = spec.viewRadius() + maxExtent;
        ParticleDispatcher.dispatchOnShard(env.packets(), anchorX, anchorZ,
                () -> emitPrepared(frozen, opts, full, radius));
    }

    private void addOp(Op op) {
        ops.add(op);
        totalPackets = Math.addExact(totalPackets, op.packetCount());
        double extent = op.maxDistanceFrom(anchorX, anchorY, anchorZ);
        if (extent > maxExtent) maxExtent = extent;
    }

    private int emitPrepared(List<Op> frozen, ParticleOptions opts, int full, double radius) {
        int minPackets = Math.min(frozen.size(), full);
        boolean longDist = radius > 32.0D;
        return ParticleDispatcher.emitBatch(
                env, spec.priority(), worldId, anchorX, anchorY, anchorZ, radius,
                full, minPackets, viewerFilter,
                granted -> buildPackets(frozen, opts, longDist, full, granted)
        );
    }

    private static List<Packet<? super ClientGamePacketListener>> buildPackets(
            List<Op> frozen, ParticleOptions opts, boolean longDist, int full, int granted
    ) {
        List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>(granted);
        if (granted >= full) {
            for (int i = 0, n = frozen.size(); i < n; i++) {
                frozen.get(i).emit(out, opts, longDist, frozen.get(i).packetCount());
            }
            return out;
        }
        int remaining = granted;
        double scale = (double) granted / (double) full;
        for (int i = 0, n = frozen.size(); i < n && remaining > 0; i++) {
            Op op = frozen.get(i);
            int opsLeft = n - i - 1;
            int maxAllowed = Math.max(1, remaining - opsLeft);
            int target = Math.clamp(Math.round(op.packetCount() * scale), 1, Math.min(op.packetCount(), maxAllowed));
            int before = out.size();
            op.emit(out, opts, longDist, target);
            remaining -= (out.size() - before);
        }
        return out;
    }
}
