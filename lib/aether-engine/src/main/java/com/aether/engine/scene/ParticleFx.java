package com.aether.engine.scene;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.protocol.PacketTransport;
import io.papermc.paper.adventure.PaperAdventure;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftParticle;
import org.joml.Vector3dc;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Zero-Bukkit-wrapper, aggregated pre-encoded fan-out particle geometry engine backed by NMS
 * {@link ClientboundLevelParticlesPacket}, Moonrise nearby-player buckets, recurrence/early-reject
 * geometry kernels, optional shard-offloaded emission, distance LOD, and pre-baked static shapes.
 */
@HotPath
@RegionThreadOnly
public final class ParticleFx {

    public static final double DEFAULT_RADIUS = 36.0D;

    /**
     * Immutable particle descriptor carrying type, optional Bukkit data, and view radius.
     * Caches resolved NMS {@link ParticleOptions} transparently (O(1) ordinal table for simple
     * data-less particles; lazy per-instance cache for data-bearing particles) with zero NMS leakage.
     */
    @ThreadSafe
    public static final class ParticleSpec {

        private static final int PARTICLE_ENUM_COUNT = Particle.values().length;
        private static final AtomicReferenceArray<@Nullable ParticleOptions> SIMPLE_CACHE =
                new AtomicReferenceArray<>(PARTICLE_ENUM_COUNT);

        private final Particle particle;
        private final @Nullable Object data;
        private final double viewRadius;
        private volatile @Nullable ParticleOptions cachedOptions;

        public ParticleSpec(Particle particle, @Nullable Object data, double viewRadius) {
            this.particle = Objects.requireNonNull(particle, "particle");
            this.data = data;
            this.viewRadius = Math.max(4.0D, viewRadius);
        }

        public static ParticleSpec of(Particle particle) { return new ParticleSpec(particle, null, DEFAULT_RADIUS); }
        public static ParticleSpec of(Particle particle, @Nullable Object data) { return new ParticleSpec(particle, data, DEFAULT_RADIUS); }

        public Particle particle() { return particle; }
        public @Nullable Object data() { return data; }
        public double viewRadius() { return viewRadius; }
        public boolean isLongDistance() { return viewRadius > 32.0D; }

        /** Eagerly resolves and caches the underlying particle options (useful on cold config paths). */
        public ParticleSpec prewarm() { resolveOptions(); return this; }

        ParticleOptions resolveOptions() {
            ParticleOptions cached = cachedOptions;
            if (cached != null) return cached;
            ParticleOptions resolved = resolveUncached(particle, data);
            this.cachedOptions = resolved;
            return resolved;
        }

        private static ParticleOptions resolveUncached(Particle particle, @Nullable Object data) {
            if (data == null && particle.getDataType() == Void.class) {
                int ord = particle.ordinal();
                ParticleOptions hit = SIMPLE_CACHE.get(ord);
                if (hit != null) return hit;
                ParticleType<?> nmsType = BuiltInRegistries.PARTICLE_TYPE.getValue(PaperAdventure.asVanilla(particle.key()));
                if (nmsType instanceof SimpleParticleType simple) {
                    SIMPLE_CACHE.set(ord, simple);
                    return simple;
                }
            }
            return CraftParticle.createParticleParam(particle, data);
        }

        @Override
        public boolean equals(@Nullable Object obj) {
            return this == obj || (obj instanceof ParticleSpec o
                    && particle == o.particle && Double.compare(viewRadius, o.viewRadius) == 0 && Objects.equals(data, o.data));
        }

        @Override public int hashCode() { return Objects.hash(particle, data, viewRadius); }
        @Override public String toString() { return "ParticleSpec[particle=" + particle + ", data=" + data + ", viewRadius=" + viewRadius + "]"; }
    }

    /** Immutable burst count, XYZ spread, and particle speed options. */
    public record BurstStyle(int count, float spreadX, float spreadY, float spreadZ, float speed) {
        public static final BurstStyle SINGLE = new BurstStyle(1, 0.0F, 0.0F, 0.0F, 0.0F);
        public BurstStyle { count = Math.max(1, count); }
    }

    /** 3-tier distance LOD policy reducing particle density for mid/far viewers. */
    public record LodPolicy(double nearRadius, double midRadius, int midDivisor, int farDivisor, int minPoints) {
        public static final LodPolicy DEFAULT = new LodPolicy(16.0D, 32.0D, 2, 4, 4);

        public LodPolicy {
            nearRadius = Math.max(1.0D, nearRadius);
            midRadius = Math.max(nearRadius, midRadius);
            midDivisor = Math.max(1, midDivisor);
            farDivisor = Math.max(midDivisor, farDivisor);
            minPoints = Math.max(1, minPoints);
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
    private final NativePacketAccess packets;

    public ParticleFx(PacketTransport transport) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.packets = EngineInternals.packetsOf(transport);
    }

    /** Coalesces multiple particle emissions within {@code work} into at most 1 Netty flush per viewer. */
    public int runInFrame(Runnable work) { return transport.runInFrame(work); }

    /** Emits a single pre-encoded particle burst to all players within {@code spec.viewRadius()}. */
    public int burst(World world, double x, double y, double z, ParticleSpec spec, BurstStyle style) {
        Objects.requireNonNull(spec, "spec");
        return ParticleDispatcher.emitBurst(packets, world, x, y, z, spec.resolveOptions(), spec.viewRadius(), Objects.requireNonNull(style, "style"));
    }

    /** Emits an approximate Gaussian cloud in 1 packet (client-side spread instead of N packets). */
    public int cloudBurst(World world, double cx, double cy, double cz, float spreadRadius, int count, float speed, ParticleSpec spec) {
        Objects.requireNonNull(spec, "spec");
        float r = Math.max(0.0F, spreadRadius);
        return ParticleDispatcher.emitBurst(packets, world, cx, cy, cz, spec.resolveOptions(),
                Math.max(spec.viewRadius(), r + 16.0D), new BurstStyle(count, r, r, r, speed));
    }

    static ClientboundLevelParticlesPacket buildBurstPacket(double x, double y, double z, ParticleSpec spec, BurstStyle style) {
        return buildBurstPacket(x, y, z, spec.resolveOptions(), spec.isLongDistance(), style);
    }

    static ClientboundLevelParticlesPacket buildBurstPacket(
            double x, double y, double z, ParticleOptions options, boolean longDist, BurstStyle style
    ) {
        return new ClientboundLevelParticlesPacket(
                options, longDist, false, x, y, z, style.spreadX(), style.spreadY(), style.spreadZ(), style.speed(), style.count()
        );
    }

    /** Emits a horizontal ring using rotation recurrence in 1 aggregated EventLoop dispatch per viewer. */
    public int ring(World world, Vector3dc center, double ringRadius, int points, ParticleSpec spec) {
        Objects.requireNonNull(center, "center");
        return emitRing(world, center.x(), center.y(), center.z(), ringRadius, points, spec, false);
    }

    public int ring(World world, double cx, double cy, double cz, double ringRadius, int points, ParticleSpec spec) {
        return emitRing(world, cx, cy, cz, ringRadius, points, spec, false);
    }

    /** Offloads ring geometry & encoding onto engine shard loops (automatically frame-coalesced). */
    public int ringAsync(World world, double cx, double cy, double cz, double ringRadius, int points, ParticleSpec spec) {
        return emitRing(world, cx, cy, cz, ringRadius, points, spec, true);
    }

    /** Emits a distance-LOD horizontal ring reducing point density for mid/far viewers. */
    public int ringLod(World world, double cx, double cy, double cz, double ringRadius, int points, ParticleSpec spec, LodPolicy lod) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(lod, "lod");
        double r = Math.max(spec.viewRadius(), ringRadius + 16.0D);
        ParticleOptions opts = spec.resolveOptions();
        return ParticleDispatcher.emitWithLod(packets, world, cx, cy, cz, r, points, lod,
                lodPoints -> ParticleGeometry.buildRingPackets(cx, cy, cz, ringRadius, lodPoints, opts, r > 32.0D));
    }

    /** Emits a straight particle beam between two points using incremental stepping. */
    public int line(World world, Vector3dc from, Vector3dc to, int steps, ParticleSpec spec) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        return emitLine(world, from.x(), from.y(), from.z(), to.x(), to.y(), to.z(), steps, spec, false);
    }

    public int line(World world, double fx, double fy, double fz, double tx, double ty, double tz, int steps, ParticleSpec spec) {
        return emitLine(world, fx, fy, fz, tx, ty, tz, steps, spec, false);
    }

    /** Offloads beam stepping & encoding onto engine shard loops (automatically frame-coalesced). */
    public int lineAsync(World world, double fx, double fy, double fz, double tx, double ty, double tz, int steps, ParticleSpec spec) {
        return emitLine(world, fx, fy, fz, tx, ty, tz, steps, spec, true);
    }

    /** Emits a deterministic spherical cloud using XY-early-reject sampling. */
    public int jitterCloud(World world, Vector3dc center, double radius, int points, long seed, ParticleSpec spec) {
        Objects.requireNonNull(center, "center");
        return emitCloud(world, center.x(), center.y(), center.z(), radius, points, seed, spec, false);
    }

    public int jitterCloud(World world, double cx, double cy, double cz, double radius, int points, long seed, ParticleSpec spec) {
        return emitCloud(world, cx, cy, cz, radius, points, seed, spec, false);
    }

    /** Offloads sphere cloud sampling & encoding onto engine shard loops. */
    public int jitterCloudAsync(World world, double cx, double cy, double cz, double radius, int points, long seed, ParticleSpec spec) {
        return emitCloud(world, cx, cy, cz, radius, points, seed, spec, true);
    }

    /** Emits a distance-LOD spherical cloud reducing point density for mid/far viewers. */
    public int jitterCloudLod(World world, double cx, double cy, double cz, double radius, int points, long seed, ParticleSpec spec, LodPolicy lod) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(lod, "lod");
        double r = Math.max(spec.viewRadius(), radius + 16.0D);
        ParticleOptions opts = spec.resolveOptions();
        return ParticleDispatcher.emitWithLod(packets, world, cx, cy, cz, r, points, lod,
                lodPoints -> ParticleGeometry.buildCloudPackets(cx, cy, cz, radius, lodPoints, seed, opts, r > 32.0D));
    }

    /** Pre-bakes a static horizontal ring into a reusable zero-encode {@link BakedParticleShape}. */
    public BakedParticleShape bakeRing(double cx, double cy, double cz, double ringRadius, int points, ParticleSpec spec) {
        Objects.requireNonNull(spec, "spec");
        double r = Math.max(spec.viewRadius(), ringRadius + 16.0D);
        List<Packet<? super ClientGamePacketListener>> batch = ParticleGeometry.buildRingPackets(
                cx, cy, cz, ringRadius, points, spec.resolveOptions(), r > 32.0D);
        return new BakedParticleShape(packets, cx, cy, cz, r, batch);
    }

    /** Pre-bakes a static particle beam into a reusable zero-encode {@link BakedParticleShape}. */
    public BakedParticleShape bakeLine(double fx, double fy, double fz, double tx, double ty, double tz, int steps, ParticleSpec spec) {
        Objects.requireNonNull(spec, "spec");
        double mx = (fx + tx) * 0.5D, my = (fy + ty) * 0.5D, mz = (fz + tz) * 0.5D;
        double r = spec.viewRadius() + ParticleGeometry.distance3d(fx, fy, fz, tx, ty, tz) * 0.5D;
        List<Packet<? super ClientGamePacketListener>> batch = ParticleGeometry.buildLinePackets(
                fx, fy, fz, tx, ty, tz, steps, spec.resolveOptions(), r > 32.0D);
        return new BakedParticleShape(packets, mx, my, mz, r, batch);
    }

    /** Pre-bakes a static spherical cloud into a reusable zero-encode {@link BakedParticleShape}. */
    public BakedParticleShape bakeJitterCloud(double cx, double cy, double cz, double radius, int points, long seed, ParticleSpec spec) {
        Objects.requireNonNull(spec, "spec");
        double r = Math.max(spec.viewRadius(), radius + 16.0D);
        List<Packet<? super ClientGamePacketListener>> batch = ParticleGeometry.buildCloudPackets(
                cx, cy, cz, radius, points, seed, spec.resolveOptions(), r > 32.0D);
        return new BakedParticleShape(packets, cx, cy, cz, r, batch);
    }

    private int emitRing(World world, double cx, double cy, double cz, double ringRadius, int points, ParticleSpec spec, boolean async) {
        Objects.requireNonNull(spec, "spec");
        double r = Math.max(spec.viewRadius(), ringRadius + 16.0D);
        ParticleOptions opts = spec.resolveOptions();
        return async
                ? ParticleDispatcher.emitBatchAsync(packets, world, cx, cy, cz, r, () -> ParticleGeometry.buildRingPackets(cx, cy, cz, ringRadius, points, opts, r > 32.0D))
                : ParticleDispatcher.emitBatchSync(packets, world, cx, cy, cz, r, () -> ParticleGeometry.buildRingPackets(cx, cy, cz, ringRadius, points, opts, r > 32.0D));
    }

    private int emitLine(World world, double fx, double fy, double fz, double tx, double ty, double tz, int steps, ParticleSpec spec, boolean async) {
        Objects.requireNonNull(spec, "spec");
        double mx = (fx + tx) * 0.5D, my = (fy + ty) * 0.5D, mz = (fz + tz) * 0.5D;
        double r = spec.viewRadius() + ParticleGeometry.distance3d(fx, fy, fz, tx, ty, tz) * 0.5D;
        ParticleOptions opts = spec.resolveOptions();
        return async
                ? ParticleDispatcher.emitBatchAsync(packets, world, mx, my, mz, r, () -> ParticleGeometry.buildLinePackets(fx, fy, fz, tx, ty, tz, steps, opts, r > 32.0D))
                : ParticleDispatcher.emitBatchSync(packets, world, mx, my, mz, r, () -> ParticleGeometry.buildLinePackets(fx, fy, fz, tx, ty, tz, steps, opts, r > 32.0D));
    }

    private int emitCloud(World world, double cx, double cy, double cz, double radius, int points, long seed, ParticleSpec spec, boolean async) {
        Objects.requireNonNull(spec, "spec");
        double r = Math.max(spec.viewRadius(), radius + 16.0D);
        ParticleOptions opts = spec.resolveOptions();
        return async
                ? ParticleDispatcher.emitBatchAsync(packets, world, cx, cy, cz, r, () -> ParticleGeometry.buildCloudPackets(cx, cy, cz, radius, points, seed, opts, r > 32.0D))
                : ParticleDispatcher.emitBatchSync(packets, world, cx, cy, cz, r, () -> ParticleGeometry.buildCloudPackets(cx, cy, cz, radius, points, seed, opts, r > 32.0D));
    }
}
