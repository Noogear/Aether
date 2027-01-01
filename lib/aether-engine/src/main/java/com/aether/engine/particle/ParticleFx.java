package com.aether.engine.particle;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.spatial.PlayerSpatialService;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Thread-safe, off-main particle emitter backed by {@link PlayerSpatialService}, pooled packet
 * fan-out, optional per-viewer filtering, distance LOD, shard-offloaded {@code *Async} dispatch,
 * and reusable {@link BakedParticleShape} frames.
 */
@HotPath
@ThreadSafe
public final class ParticleFx {

    public static final double DEFAULT_RADIUS = 36.0D;

    /**
     * Immutable particle descriptor carrying type, optional Bukkit data, view radius, and budget priority.
     * Caches resolved NMS {@link ParticleOptions} transparently across repeated emissions.
     */
    @ThreadSafe
    public static final class ParticleSpec {

        private final Particle particle;
        private final @Nullable Object data;
        private final double viewRadius;
        private final ParticleBudget.Priority priority;
        private volatile @Nullable ParticleOptions cachedOptions;

        public ParticleSpec(Particle particle, @Nullable Object data, double viewRadius) {
            this(particle, data, viewRadius, ParticleBudget.Priority.NORMAL);
        }

        public ParticleSpec(
                Particle particle, @Nullable Object data, double viewRadius, ParticleBudget.Priority priority
        ) {
            this.particle = Objects.requireNonNull(particle, "particle");
            this.data = data;
            this.viewRadius = ParticleGeometry.requireMinDouble(viewRadius, 4.0D, "viewRadius");
            this.priority = Objects.requireNonNull(priority, "priority");
        }

        public static ParticleSpec of(Particle particle) { return new ParticleSpec(particle, null, DEFAULT_RADIUS); }
        public static ParticleSpec of(Particle particle, @Nullable Object data) { return new ParticleSpec(particle, data, DEFAULT_RADIUS); }

        public Particle particle() { return particle; }
        public @Nullable Object data() { return data; }
        public double viewRadius() { return viewRadius; }
        public ParticleBudget.Priority priority() { return priority; }
        public boolean isLongDistance() { return viewRadius > 32.0D; }

        public ParticleSpec withViewRadius(double nextRadius) {
            return new ParticleSpec(particle, data, nextRadius, priority);
        }

        public ParticleSpec withPriority(ParticleBudget.Priority nextPriority) {
            return new ParticleSpec(particle, data, viewRadius, nextPriority);
        }

        /** Eagerly resolves and caches the underlying particle options on cold config paths. */
        public ParticleSpec prewarm() {
            resolveOptions();
            return this;
        }

        ParticleOptions resolveOptions() {
            ParticleOptions hit = cachedOptions;
            if (hit != null) {
                return hit;
            }
            ParticleOptions resolved = EngineInternals.nmsParticleOptions(particle, data);
            cachedOptions = resolved;
            return resolved;
        }

        @Override
        public boolean equals(@Nullable Object obj) {
            return this == obj || (obj instanceof ParticleSpec o
                    && particle == o.particle && priority == o.priority
                    && Double.compare(viewRadius, o.viewRadius) == 0 && Objects.equals(data, o.data));
        }

        @Override public int hashCode() { return Objects.hash(particle, data, viewRadius, priority); }
        @Override public String toString() {
            return "ParticleSpec[particle=" + particle + ", data=" + data
                    + ", viewRadius=" + viewRadius + ", priority=" + priority + "]";
        }
    }

    /** Immutable burst count (0 enables protocol directional velocity / note-hue mode), XYZ spread, and speed. */
    public record BurstStyle(int count, float spreadX, float spreadY, float spreadZ, float speed) {
        public static final BurstStyle SINGLE = new BurstStyle(1, 0.0F, 0.0F, 0.0F, 0.0F);
        public BurstStyle {
            ParticleGeometry.requireMinInt(count, 0, "count");
            ParticleGeometry.requireFinite(spreadX, "spreadX");
            ParticleGeometry.requireFinite(spreadY, "spreadY");
            ParticleGeometry.requireFinite(spreadZ, "spreadZ");
            ParticleGeometry.requireFinite(speed, "speed");
        }
    }

    /** 3-tier distance LOD policy reducing particle density for mid/far viewers. */
    public record LodPolicy(double nearRadius, double midRadius, int midDivisor, int farDivisor, int minPoints) {
        public static final LodPolicy DEFAULT = new LodPolicy(16.0D, 32.0D, 2, 4, 4);

        public LodPolicy {
            ParticleGeometry.requireMinDouble(nearRadius, 1.0D, "nearRadius");
            ParticleGeometry.requireMinDouble(midRadius, nearRadius, "midRadius");
            ParticleGeometry.requireMinInt(midDivisor, 1, "midDivisor");
            ParticleGeometry.requireMinInt(farDivisor, midDivisor, "farDivisor");
            ParticleGeometry.requireMinInt(minPoints, 1, "minPoints");
        }

        public int pointsForDistanceSq(int fullPoints, double distanceSq) {
            if (distanceSq <= nearRadiusSq()) return Math.max(minPoints, fullPoints);
            if (distanceSq <= midRadiusSq()) return midPoints(fullPoints);
            return farPoints(fullPoints);
        }

        double nearRadiusSq() { return nearRadius * nearRadius; }
        double midRadiusSq() { return midRadius * midRadius; }
        int midPoints(int fullPoints) { return Math.max(minPoints, fullPoints / midDivisor); }
        int farPoints(int fullPoints) { return Math.max(minPoints, fullPoints / farDivisor); }
    }

    private final PacketTransport transport;
    private final ParticleDispatcher.Env env;

    public ParticleFx(PacketTransport transport, PlayerSpatialService spatialService, ParticleBudget budget) {
        this.transport = Objects.requireNonNull(transport, "transport");
        NativePacketAccess packets = transport.sessions().requireCapability(NativePacketAccess.class);
        SpatialTrackAccess spatial = Objects.requireNonNull(spatialService, "spatialService")
                .sessions().requireCapability(SpatialTrackAccess.class);
        this.env = new ParticleDispatcher.Env(packets, spatial, Objects.requireNonNull(budget, "budget"));
    }

    /** Returns the shared particle packet budget governing all emissions through this emitter. */
    public ParticleBudget budget() { return env.budget(); }

    /** Coalesces multiple particle emissions within {@code work} into at most 1 Netty flush per viewer. */
    public int runInFrame(Runnable work) { return transport.runInFrame(work); }

    /** Starts a batched particle emission anchored at {@code (cx, cy, cz)} sharing one shard hop and viewer scan. */
    public ParticleBatch batch(UUID worldId, double cx, double cy, double cz, ParticleSpec spec) {
        return new ParticleBatch(env, worldId, cx, cy, cz, spec, null);
    }

    public ParticleBatch batch(
            UUID worldId, double cx, double cy, double cz, ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        return new ParticleBatch(env, worldId, cx, cy, cz, spec, viewerFilter);
    }

    /** Emits a single particle burst immediately on the caller thread (safe on shards or tick threads). */
    public int burst(World world, double x, double y, double z, ParticleSpec spec, BurstStyle style) {
        return burst(Objects.requireNonNull(world, "world").getUID(), x, y, z, spec, style, null);
    }

    public int burst(
            UUID worldId, double x, double y, double z, ParticleSpec spec, BurstStyle style,
            @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(style, "style");
        return ParticleDispatcher.emitBurst(
                env, spec.priority(), worldId, x, y, z, spec.resolveOptions(), spec.viewRadius(), style, viewerFilter
        );
    }

    /** Offloads viewer lookup, encoding, and fan-out for a burst onto an engine shard (inline on shards). */
    public void burstAsync(World world, double x, double y, double z, ParticleSpec spec, BurstStyle style) {
        burstAsync(Objects.requireNonNull(world, "world").getUID(), x, y, z, spec, style, null);
    }

    public void burstAsync(
            UUID worldId, double x, double y, double z, ParticleSpec spec, BurstStyle style,
            @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(style, "style");
        ParticleOptions opts = spec.resolveOptions();
        ParticleDispatcher.dispatchOnShard(env.packets(), x, z, () -> ParticleDispatcher.emitBurst(
                env, spec.priority(), worldId, x, y, z, opts, spec.viewRadius(), style, viewerFilter));
    }

    /** Emits a Gaussian spread cloud in 1 packet per viewer on the caller thread. */
    public int cloudBurst(World world, double cx, double cy, double cz, float spreadRadius, int count, float speed, ParticleSpec spec) {
        return cloudBurst(Objects.requireNonNull(world, "world").getUID(), cx, cy, cz, spreadRadius, count, speed, spec, null);
    }

    public int cloudBurst(
            UUID worldId, double cx, double cy, double cz, float spreadRadius, int count, float speed,
            ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(spec, "spec");
        ParticleGeometry.requireNonNegativeFinite(spreadRadius, "spreadRadius");
        return ParticleDispatcher.emitBurst(env, spec.priority(), worldId, cx, cy, cz, spec.resolveOptions(),
                Math.max(spec.viewRadius(), spreadRadius + 16.0D), new BurstStyle(count, spreadRadius, spreadRadius, spreadRadius, speed), viewerFilter);
    }

    /** Offloads a 1-packet Gaussian cloud onto an engine shard (inline on shards). */
    public void cloudBurstAsync(
            UUID worldId, double cx, double cy, double cz, float spreadRadius, int count, float speed,
            ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(spec, "spec");
        ParticleGeometry.requireNonNegativeFinite(spreadRadius, "spreadRadius");
        ParticleOptions opts = spec.resolveOptions();
        double radius = Math.max(spec.viewRadius(), spreadRadius + 16.0D);
        BurstStyle style = new BurstStyle(count, spreadRadius, spreadRadius, spreadRadius, speed);
        ParticleDispatcher.dispatchOnShard(env.packets(), cx, cz, () -> ParticleDispatcher.emitBurst(
                env, spec.priority(), worldId, cx, cy, cz, opts, radius, style, viewerFilter));
    }

    /** Emits a horizontal ring on the caller thread. */
    public int ring(World world, double cx, double cy, double cz, double ringRadius, int points, ParticleSpec spec) {
        return ring(Objects.requireNonNull(world, "world").getUID(), cx, cy, cz, ringRadius, points, spec, null);
    }

    public int ring(
            UUID worldId, double cx, double cy, double cz, double ringRadius, int points,
            ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        double r = ParticleGeometry.requireRingRadius(Objects.requireNonNull(spec, "spec").viewRadius(), ringRadius, points);
        ParticleOptions opts = spec.resolveOptions();
        return ParticleDispatcher.emitBatch(env, spec.priority(), worldId, cx, cy, cz, r, points, 3, viewerFilter,
                n -> ParticleGeometry.buildRingPackets(cx, cy, cz, ringRadius, Math.max(3, n), opts, r > 32.0D));
    }

    /** Offloads ring lookup, geometry, and encoding onto an engine shard (inline on shards). */
    public void ringAsync(World world, double cx, double cy, double cz, double ringRadius, int points, ParticleSpec spec) {
        ringAsync(Objects.requireNonNull(world, "world").getUID(), cx, cy, cz, ringRadius, points, spec, null);
    }

    public void ringAsync(
            UUID worldId, double cx, double cy, double cz, double ringRadius, int points,
            ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        double r = ParticleGeometry.requireRingRadius(Objects.requireNonNull(spec, "spec").viewRadius(), ringRadius, points);
        ParticleOptions opts = spec.resolveOptions();
        ParticleDispatcher.dispatchOnShard(env.packets(), cx, cz, () -> ParticleDispatcher.emitBatch(
                env, spec.priority(), worldId, cx, cy, cz, r, points, 3, viewerFilter,
                n -> ParticleGeometry.buildRingPackets(cx, cy, cz, ringRadius, Math.max(3, n), opts, r > 32.0D)));
    }

    /** Emits a distance-LOD horizontal ring on the caller thread. */
    public int ringLod(
            UUID worldId, double cx, double cy, double cz, double ringRadius, int points,
            ParticleSpec spec, LodPolicy lod, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(lod, "lod");
        double r = ParticleGeometry.requireRingRadius(Objects.requireNonNull(spec, "spec").viewRadius(), ringRadius, points);
        ParticleOptions opts = spec.resolveOptions();
        return ParticleDispatcher.emitWithLod(env, spec.priority(), worldId, cx, cy, cz, r, points, lod, viewerFilter,
                lodPoints -> ParticleGeometry.buildRingPackets(cx, cy, cz, ringRadius, Math.max(3, lodPoints), opts, r > 32.0D));
    }

    /** Offloads distance-LOD ring lookup, bucketing, and encoding onto an engine shard. */
    public void ringLodAsync(
            UUID worldId, double cx, double cy, double cz, double ringRadius, int points,
            ParticleSpec spec, LodPolicy lod, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(lod, "lod");
        double r = ParticleGeometry.requireRingRadius(Objects.requireNonNull(spec, "spec").viewRadius(), ringRadius, points);
        ParticleOptions opts = spec.resolveOptions();
        ParticleDispatcher.dispatchOnShard(env.packets(), cx, cz, () -> ParticleDispatcher.emitWithLod(
                env, spec.priority(), worldId, cx, cy, cz, r, points, lod, viewerFilter,
                lodPoints -> ParticleGeometry.buildRingPackets(cx, cy, cz, ringRadius, Math.max(3, lodPoints), opts, r > 32.0D)));
    }

    /** Emits a straight particle beam on the caller thread. */
    public int line(World world, double fx, double fy, double fz, double tx, double ty, double tz, int steps, ParticleSpec spec) {
        return line(Objects.requireNonNull(world, "world").getUID(), fx, fy, fz, tx, ty, tz, steps, spec, null);
    }

    public int line(
            UUID worldId, double fx, double fy, double fz, double tx, double ty, double tz,
            int steps, ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        double r = ParticleGeometry.requireLineRadius(Objects.requireNonNull(spec, "spec").viewRadius(), fx, fy, fz, tx, ty, tz, steps);
        ParticleOptions opts = spec.resolveOptions();
        return ParticleDispatcher.emitBatch(env, spec.priority(), worldId,
                (fx + tx) * 0.5D, (fy + ty) * 0.5D, (fz + tz) * 0.5D, r, steps, 2, viewerFilter,
                n -> ParticleGeometry.buildLinePackets(fx, fy, fz, tx, ty, tz, Math.max(2, n), opts, r > 32.0D));
    }

    /** Offloads beam lookup, stepping, and encoding onto an engine shard (inline on shards). */
    public void lineAsync(World world, double fx, double fy, double fz, double tx, double ty, double tz, int steps, ParticleSpec spec) {
        lineAsync(Objects.requireNonNull(world, "world").getUID(), fx, fy, fz, tx, ty, tz, steps, spec, null);
    }

    public void lineAsync(
            UUID worldId, double fx, double fy, double fz, double tx, double ty, double tz,
            int steps, ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        double r = ParticleGeometry.requireLineRadius(Objects.requireNonNull(spec, "spec").viewRadius(), fx, fy, fz, tx, ty, tz, steps);
        double mx = (fx + tx) * 0.5D;
        double my = (fy + ty) * 0.5D;
        double mz = (fz + tz) * 0.5D;
        ParticleOptions opts = spec.resolveOptions();
        ParticleDispatcher.dispatchOnShard(env.packets(), mx, mz, () -> ParticleDispatcher.emitBatch(
                env, spec.priority(), worldId, mx, my, mz, r, steps, 2, viewerFilter,
                n -> ParticleGeometry.buildLinePackets(fx, fy, fz, tx, ty, tz, Math.max(2, n), opts, r > 32.0D)));
    }

    /** Emits a deterministic spherical cloud on the caller thread. */
    public int jitterCloud(World world, double cx, double cy, double cz, double radius, int points, long seed, ParticleSpec spec) {
        return jitterCloud(Objects.requireNonNull(world, "world").getUID(), cx, cy, cz, radius, points, seed, spec, null);
    }

    public int jitterCloud(
            UUID worldId, double cx, double cy, double cz, double radius, int points, long seed,
            ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        double r = ParticleGeometry.requireCloudRadius(Objects.requireNonNull(spec, "spec").viewRadius(), radius, points);
        ParticleOptions opts = spec.resolveOptions();
        return ParticleDispatcher.emitBatch(env, spec.priority(), worldId, cx, cy, cz, r, points, 1, viewerFilter,
                n -> ParticleGeometry.buildCloudPackets(cx, cy, cz, radius, n, seed, opts, r > 32.0D));
    }

    /** Offloads spherical cloud lookup, sampling, and encoding onto an engine shard. */
    public void jitterCloudAsync(
            UUID worldId, double cx, double cy, double cz, double radius, int points, long seed,
            ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        double r = ParticleGeometry.requireCloudRadius(Objects.requireNonNull(spec, "spec").viewRadius(), radius, points);
        ParticleOptions opts = spec.resolveOptions();
        ParticleDispatcher.dispatchOnShard(env.packets(), cx, cz, () -> ParticleDispatcher.emitBatch(
                env, spec.priority(), worldId, cx, cy, cz, r, points, 1, viewerFilter,
                n -> ParticleGeometry.buildCloudPackets(cx, cy, cz, radius, n, seed, opts, r > 32.0D)));
    }

    /** Offloads distance-LOD spherical cloud lookup, bucketing, and encoding onto an engine shard. */
    public void jitterCloudLodAsync(
            UUID worldId, double cx, double cy, double cz, double radius, int points, long seed,
            ParticleSpec spec, LodPolicy lod, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(lod, "lod");
        double r = ParticleGeometry.requireCloudRadius(Objects.requireNonNull(spec, "spec").viewRadius(), radius, points);
        ParticleOptions opts = spec.resolveOptions();
        ParticleDispatcher.dispatchOnShard(env.packets(), cx, cz, () -> ParticleDispatcher.emitWithLod(
                env, spec.priority(), worldId, cx, cy, cz, r, points, lod, viewerFilter,
                lodPoints -> ParticleGeometry.buildCloudPackets(cx, cy, cz, radius, lodPoints, seed, opts, r > 32.0D)));
    }

    /** Emits a formula-driven parametric trajectory immediately on the caller thread. */
    public int parametric(
            UUID worldId, ParametricParticleSpec.Frame frame, int points,
            ParametricParticleSpec trajectory, ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        double r = requireParametricRadius(frame, points, trajectory, spec);
        ParticleOptions opts = spec.resolveOptions();
        return ParticleDispatcher.emitBatch(env, spec.priority(), worldId, frame.cx(), frame.cy(), frame.cz(),
                r, points, 1, viewerFilter,
                n -> ParticleGeometry.buildParametricPackets(frame, n, trajectory, opts, r > 32.0D));
    }

    /** Offloads formula evaluation, viewer discovery, and encoding onto an engine shard (inline on shards). */
    public void parametricAsync(
            UUID worldId, ParametricParticleSpec.Frame frame, int points,
            ParametricParticleSpec trajectory, ParticleSpec spec, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        double r = requireParametricRadius(frame, points, trajectory, spec);
        ParticleOptions opts = spec.resolveOptions();
        ParticleDispatcher.dispatchOnShard(env.packets(), frame.cx(), frame.cz(), () -> ParticleDispatcher.emitBatch(
                env, spec.priority(), worldId, frame.cx(), frame.cy(), frame.cz(), r, points, 1, viewerFilter,
                n -> ParticleGeometry.buildParametricPackets(frame, n, trajectory, opts, r > 32.0D)));
    }

    /** Offloads distance-LOD parametric evaluation and encoding onto an engine shard. */
    public void parametricLodAsync(
            UUID worldId, ParametricParticleSpec.Frame frame, int points,
            ParametricParticleSpec trajectory, ParticleSpec spec, LodPolicy lod, @Nullable Predicate<Player> viewerFilter
    ) {
        Objects.requireNonNull(worldId, "worldId");
        Objects.requireNonNull(lod, "lod");
        double r = requireParametricRadius(frame, points, trajectory, spec);
        ParticleOptions opts = spec.resolveOptions();
        ParticleDispatcher.dispatchOnShard(env.packets(), frame.cx(), frame.cz(), () -> ParticleDispatcher.emitWithLod(
                env, spec.priority(), worldId, frame.cx(), frame.cy(), frame.cz(), r, points, lod, viewerFilter,
                lodPoints -> ParticleGeometry.buildParametricPackets(frame, lodPoints, trajectory, opts, r > 32.0D)));
    }

    /** Pre-bakes a static formula-driven trajectory into a reusable {@link BakedParticleShape}. */
    public BakedParticleShape bakeParametric(
            ParametricParticleSpec.Frame frame, int points, ParametricParticleSpec trajectory, ParticleSpec spec
    ) {
        double r = requireParametricRadius(frame, points, trajectory, spec);
        var batch = ParticleGeometry.buildParametricPackets(frame, points, trajectory, spec.resolveOptions(), r > 32.0D);
        return new BakedParticleShape(env, spec.priority(), frame.cx(), frame.cy(), frame.cz(), r, batch);
    }

    /** Pre-bakes a static horizontal ring into a reusable {@link BakedParticleShape}. */
    public BakedParticleShape bakeRing(double cx, double cy, double cz, double ringRadius, int points, ParticleSpec spec) {
        double r = ParticleGeometry.requireRingRadius(Objects.requireNonNull(spec, "spec").viewRadius(), ringRadius, points);
        var batch = ParticleGeometry.buildRingPackets(cx, cy, cz, ringRadius, points, spec.resolveOptions(), r > 32.0D);
        return new BakedParticleShape(env, spec.priority(), cx, cy, cz, r, batch);
    }

    /** Pre-bakes a static particle beam into a reusable {@link BakedParticleShape}. */
    public BakedParticleShape bakeLine(double fx, double fy, double fz, double tx, double ty, double tz, int steps, ParticleSpec spec) {
        double r = ParticleGeometry.requireLineRadius(Objects.requireNonNull(spec, "spec").viewRadius(), fx, fy, fz, tx, ty, tz, steps);
        var batch = ParticleGeometry.buildLinePackets(fx, fy, fz, tx, ty, tz, steps, spec.resolveOptions(), r > 32.0D);
        return new BakedParticleShape(env, spec.priority(), (fx + tx) * 0.5D, (fy + ty) * 0.5D, (fz + tz) * 0.5D, r, batch);
    }

    /** Pre-bakes a static spherical cloud into a reusable {@link BakedParticleShape}. */
    public BakedParticleShape bakeJitterCloud(double cx, double cy, double cz, double radius, int points, long seed, ParticleSpec spec) {
        double r = ParticleGeometry.requireCloudRadius(Objects.requireNonNull(spec, "spec").viewRadius(), radius, points);
        var batch = ParticleGeometry.buildCloudPackets(cx, cy, cz, radius, points, seed, spec.resolveOptions(), r > 32.0D);
        return new BakedParticleShape(env, spec.priority(), cx, cy, cz, r, batch);
    }

    static ClientboundLevelParticlesPacket buildBurstPacket(
            double x, double y, double z, ParticleOptions options, boolean longDist, BurstStyle style
    ) {
        return EngineInternals.buildParticlePacket(
                x, y, z, options, longDist, style.spreadX(), style.spreadY(), style.spreadZ(), style.speed(), style.count()
        );
    }

    private static double requireParametricRadius(
            ParametricParticleSpec.Frame frame, int points, ParametricParticleSpec trajectory, ParticleSpec spec
    ) {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(trajectory, "trajectory");
        Objects.requireNonNull(spec, "spec");
        ParticleGeometry.requireMinInt(points, 1, "points");
        return trajectory.effectiveRadius(spec.viewRadius(), frame.scale());
    }
}
