package com.aether.engine.scene;

import ca.spottedleaf.moonrise.common.util.SimpleThreadUnsafeRandom;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.spatial.NearbyPlayerQuery;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftParticle;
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

    private static final double DEFAULT_RADIUS = 36.0D;

    private final NativePacketAccess packets;

    public ParticleFx(PacketTransport transport) {
        this.packets = PacketTransport.internalAccess(Objects.requireNonNull(transport, "transport"));
    }

    /** Emits a single pre-encoded particle burst to all players within {@code viewRadius}. */
    public <T> int burst(
            World world,
            Particle particle,
            @Nullable T data,
            double x,
            double y,
            double z,
            int count,
            float spreadX,
            float spreadY,
            float spreadZ,
            float speed,
            double viewRadius
    ) {
        List<Connection> targets = nearbyConnections(world, x, y, z, viewRadius);
        if (targets.isEmpty()) return 0;
        ParticleOptions options = CraftParticle.createParticleParam(particle, data);
        ClientboundLevelParticlesPacket pkt = new ClientboundLevelParticlesPacket(
                options, viewRadius > 32.0D, false, x, y, z, spreadX, spreadY, spreadZ, speed, Math.max(1, count)
        );
        packets.broadcastPacket(targets, pkt);
        return targets.size();
    }

    /** Emits a horizontal ring of {@code points} pre-encoded particles in 1 EventLoop dispatch per viewer. */
    public <T> int ring(
            World world,
            Particle particle,
            @Nullable T data,
            double centerX,
            double centerY,
            double centerZ,
            double ringRadius,
            int points,
            double viewRadius
    ) {
        int safePoints = Math.max(3, points);
        double effectiveRadius = Math.max(viewRadius, ringRadius + 16.0D);
        List<Connection> targets = nearbyConnections(world, centerX, centerY, centerZ, effectiveRadius);
        if (targets.isEmpty()) return 0;
        ParticleOptions options = CraftParticle.createParticleParam(particle, data);
        boolean longDist = effectiveRadius > 32.0D;
        double step = (Math.PI * 2.0D) / safePoints;
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(safePoints);
        for (int i = 0; i < safePoints; i++) {
            double angle = i * step;
            double px = centerX + Math.cos(angle) * ringRadius;
            double pz = centerZ + Math.sin(angle) * ringRadius;
            batch.add(new ClientboundLevelParticlesPacket(
                    options, longDist, false, px, centerY, pz, 0.0F, 0.0F, 0.0F, 0.0F, 1
            ));
        }
        packets.broadcastPacketBatch(targets, batch);
        return targets.size();
    }

    /** Emits a straight particle beam between two points in 1 EventLoop dispatch per viewer. */
    public <T> int line(
            World world,
            Particle particle,
            @Nullable T data,
            double x1,
            double y1,
            double z1,
            double x2,
            double y2,
            double z2,
            int steps
    ) {
        int safeSteps = Math.max(2, steps);
        double midX = (x1 + x2) * 0.5D;
        double midY = (y1 + y2) * 0.5D;
        double midZ = (z1 + z2) * 0.5D;
        double effectiveRadius = DEFAULT_RADIUS + Math.hypot(Math.hypot(x2 - x1, y2 - y1), z2 - z1) * 0.5D;
        List<Connection> targets = nearbyConnections(world, midX, midY, midZ, effectiveRadius);
        if (targets.isEmpty()) return 0;
        ParticleOptions options = CraftParticle.createParticleParam(particle, data);
        boolean longDist = effectiveRadius > 32.0D;
        double inv = 1.0D / (safeSteps - 1);
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(safeSteps);
        for (int i = 0; i < safeSteps; i++) {
            double t = i * inv;
            batch.add(new ClientboundLevelParticlesPacket(
                    options, longDist, false,
                    x1 + (x2 - x1) * t, y1 + (y2 - y1) * t, z1 + (z2 - z1) * t,
                    0.0F, 0.0F, 0.0F, 0.0F, 1
            ));
        }
        packets.broadcastPacketBatch(targets, batch);
        return targets.size();
    }

    /** Emits a jittered spherical cloud using Moonrise {@link SimpleThreadUnsafeRandom} in 1 dispatch per viewer. */
    public <T> int jitterCloud(
            World world,
            Particle particle,
            @Nullable T data,
            double centerX,
            double centerY,
            double centerZ,
            double radius,
            int points,
            long seed
    ) {
        double effectiveRadius = Math.max(DEFAULT_RADIUS, radius + 16.0D);
        List<Connection> targets = nearbyConnections(world, centerX, centerY, centerZ, effectiveRadius);
        if (targets.isEmpty()) return 0;
        ParticleOptions options = CraftParticle.createParticleParam(particle, data);
        boolean longDist = effectiveRadius > 32.0D;
        SimpleThreadUnsafeRandom rng = new SimpleThreadUnsafeRandom(seed);
        int safePoints = Math.max(1, points);
        List<Packet<? super ClientGamePacketListener>> batch = new ArrayList<>(safePoints);
        for (int i = 0; i < safePoints; i++) {
            batch.add(buildSpherePoint(options, longDist, rng, centerX, centerY, centerZ, radius));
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
            if (conn != null && packets.isPlayReady(conn)) {
                targets.add(conn);
            }
        });
        return targets;
    }
}
