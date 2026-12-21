package com.aether.engine.scene;

import ca.spottedleaf.moonrise.common.util.SimpleThreadUnsafeRandom;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.engine.internal.EngineInternals;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.spatial.NearbyPlayerQuery;
import io.papermc.paper.adventure.PaperAdventure;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftParticle;
import org.joml.Vector3dc;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Zero-Bukkit-wrapper, pre-encoded fan-out particle geometry engine backed by NMS
 * {@link ClientboundLevelParticlesPacket}, Moonrise {@link NearbyPlayerQuery},
 * {@link SimpleThreadUnsafeRandom}, and {@link PacketTransport} frame-coalesced broadcasting.
 */
@HotPath
@RegionThreadOnly
public final class ParticleFx {

    public static final double DEFAULT_RADIUS = 36.0D;

    /** Immutable particle descriptor carrying type, optional Bukkit data, and view radius. */
    public record ParticleSpec(Particle particle, @Nullable Object data, double viewRadius) {
        public ParticleSpec {
            Objects.requireNonNull(particle, "particle");
            viewRadius = Math.max(4.0D, viewRadius);
        }

        public static ParticleSpec of(Particle particle) { return new ParticleSpec(particle, null, DEFAULT_RADIUS); }
        public static ParticleSpec of(Particle particle, @Nullable Object data) { return new ParticleSpec(particle, data, DEFAULT_RADIUS); }
    }

    /** Immutable burst count, XYZ spread, and particle speed options. */
    public record BurstStyle(int count, float spreadX, float spreadY, float spreadZ, float speed) {
        public static final BurstStyle SINGLE = new BurstStyle(1, 0.0F, 0.0F, 0.0F, 0.0F);
        public BurstStyle { count = Math.max(1, count); }
    }

    private final NativePacketAccess packets;

    public ParticleFx(PacketTransport transport) {
        this.packets = EngineInternals.packetsOf(Objects.requireNonNull(transport, "transport"));
    }

    /** Emits a single pre-encoded particle burst to all players within {@code spec.viewRadius()}. */
    public int burst(World world, double x, double y, double z, ParticleSpec spec, BurstStyle style) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(style, "style");
        List<Connection> targets = nearbyConnections(world, x, y, z, spec.viewRadius());
        if (targets.isEmpty()) return 0;
        packets.broadcastPacket(targets, buildBurstPacket(x, y, z, spec, style));
        return targets.size();
    }

    /** Package-private shared particle burst packet builder reused by viewer-filtered {@link SceneHandle#emitParticle}. */
    static ClientboundLevelParticlesPacket buildBurstPacket(
            double x, double y, double z, ParticleSpec spec, BurstStyle style
    ) {
        return new ClientboundLevelParticlesPacket(
                resolveOptions(spec), spec.viewRadius() > 32.0D, false, x, y, z,
                style.spreadX(), style.spreadY(), style.spreadZ(), style.speed(), style.count()
        );
    }

    /** Direct BuiltInRegistries fast path for dataless SimpleParticleTypes; CraftParticle fallback for parameterized data. */
    private static ParticleOptions resolveOptions(ParticleSpec spec) {
        if (spec.data() == null) {
            ParticleType<?> type = BuiltInRegistries.PARTICLE_TYPE.getValue(PaperAdventure.asVanilla(spec.particle().key()));
            if (type instanceof ParticleOptions simple) return simple;
        }
        return CraftParticle.createParticleParam(spec.particle(), spec.data());
    }

    /** Emits a horizontal ring of {@code points} pre-encoded particles in 1 EventLoop dispatch per viewer. */
    public int ring(World world, Vector3dc center, double ringRadius, int points, ParticleSpec spec) {
        Objects.requireNonNull(center, "center");
        Objects.requireNonNull(spec, "spec");
        int safePoints = Math.max(3, points);
        double effectiveRadius = Math.max(spec.viewRadius(), ringRadius + 16.0D);
        List<Connection> targets = nearbyConnections(world, center.x(), center.y(), center.z(), effectiveRadius);
        if (targets.isEmpty()) return 0;
        ParticleOptions options = resolveOptions(spec);
        boolean longDist = effectiveRadius > 32.0D;
        double step = (Math.PI * 2.0D) / safePoints;
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(safePoints);
        for (int i = 0; i < safePoints; i++) {
            double angle = i * step;
            batch.add(new ClientboundLevelParticlesPacket(
                    options, longDist, false,
                    center.x() + Math.cos(angle) * ringRadius, center.y(), center.z() + Math.sin(angle) * ringRadius,
                    0.0F, 0.0F, 0.0F, 0.0F, 1
            ));
        }
        packets.broadcastPacketBatch(targets, batch);
        return targets.size();
    }

    /** Emits a straight particle beam between two points in 1 EventLoop dispatch per viewer. */
    public int line(World world, Vector3dc from, Vector3dc to, int steps, ParticleSpec spec) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(spec, "spec");
        int safeSteps = Math.max(2, steps);
        double midX = (from.x() + to.x()) * 0.5D;
        double midY = (from.y() + to.y()) * 0.5D;
        double midZ = (from.z() + to.z()) * 0.5D;
        double effectiveRadius = spec.viewRadius() + from.distance(to) * 0.5D;
        List<Connection> targets = nearbyConnections(world, midX, midY, midZ, effectiveRadius);
        if (targets.isEmpty()) return 0;
        ParticleOptions options = resolveOptions(spec);
        boolean longDist = effectiveRadius > 32.0D;
        double inv = 1.0D / (safeSteps - 1);
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(safeSteps);
        for (int i = 0; i < safeSteps; i++) {
            double t = i * inv;
            batch.add(new ClientboundLevelParticlesPacket(
                    options, longDist, false,
                    from.x() + (to.x() - from.x()) * t, from.y() + (to.y() - from.y()) * t, from.z() + (to.z() - from.z()) * t,
                    0.0F, 0.0F, 0.0F, 0.0F, 1
            ));
        }
        packets.broadcastPacketBatch(targets, batch);
        return targets.size();
    }

    /** Emits a jittered spherical cloud using Moonrise {@link SimpleThreadUnsafeRandom} in 1 dispatch per viewer. */
    public int jitterCloud(World world, Vector3dc center, double radius, int points, long seed, ParticleSpec spec) {
        Objects.requireNonNull(center, "center");
        Objects.requireNonNull(spec, "spec");
        double effectiveRadius = Math.max(spec.viewRadius(), radius + 16.0D);
        List<Connection> targets = nearbyConnections(world, center.x(), center.y(), center.z(), effectiveRadius);
        if (targets.isEmpty()) return 0;
        ParticleOptions options = resolveOptions(spec);
        boolean longDist = effectiveRadius > 32.0D;
        SimpleThreadUnsafeRandom rng = new SimpleThreadUnsafeRandom(seed);
        int safePoints = Math.max(1, points);
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(safePoints);
        for (int i = 0; i < safePoints; i++) {
            batch.add(buildSpherePoint(options, longDist, rng, center.x(), center.y(), center.z(), radius));
        }
        packets.broadcastPacketBatch(targets, batch);
        return targets.size();
    }

    private static ClientboundLevelParticlesPacket buildSpherePoint(
            ParticleOptions options, boolean longDist, SimpleThreadUnsafeRandom rng,
            double cx, double cy, double cz, double radius
    ) {
        double dx, dy, dz;
        do {
            dx = rng.nextDouble() * 2.0D - 1.0D;
            dy = rng.nextDouble() * 2.0D - 1.0D;
            dz = rng.nextDouble() * 2.0D - 1.0D;
        } while (dx * dx + dy * dy + dz * dz > 1.0D);
        return new ClientboundLevelParticlesPacket(
                options, longDist, false, cx + dx * radius, cy + dy * radius, cz + dz * radius,
                0.0F, 0.0F, 0.0F, 0.0F, 1
        );
    }

    private List<Connection> nearbyConnections(World world, double x, double y, double z, double radius) {
        List<Connection> targets = new ArrayList<>(8);
        NearbyPlayerQuery.forEachWithinRadius(world, x, y, z, radius, player -> {
            Connection conn = packets.resolveConnection(player);
            if (conn != null && packets.isPlayReady(conn)) targets.add(conn);
        });
        return targets;
    }
}
