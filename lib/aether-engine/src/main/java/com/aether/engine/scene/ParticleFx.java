package com.aether.engine.scene;

import ca.spottedleaf.moonrise.common.util.SimpleThreadUnsafeRandom;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.protocol.PacketTransport;
import com.aether.engine.spatial.NearbyPlayerQuery;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.network.Connection;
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

    private final PacketTransport transport;
    private final NativePacketAccess packets;

    public ParticleFx(PacketTransport transport) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.packets = PacketTransport.internalAccess(transport);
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
                options, false, false, x, y, z, spreadX, spreadY, spreadZ, speed, Math.max(1, count)
        );
        packets.broadcastPacket(targets, pkt);
        return targets.size();
    }

    /** Emits a horizontal ring of {@code points} pre-encoded particles coalesced into 1 flush per viewer. */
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
        List<Connection> targets = nearbyConnections(world, centerX, centerY, centerZ, Math.max(viewRadius, ringRadius + 16.0D));
        if (targets.isEmpty()) return 0;
        ParticleOptions options = CraftParticle.createParticleParam(particle, data);
        double step = (Math.PI * 2.0D) / safePoints;
        transport.runInFrame(() -> {
            for (int i = 0; i < safePoints; i++) {
                double angle = i * step;
                double px = centerX + Math.cos(angle) * ringRadius;
                double pz = centerZ + Math.sin(angle) * ringRadius;
                packets.broadcastPacket(targets, new ClientboundLevelParticlesPacket(
                        options, false, false, px, centerY, pz, 0.0F, 0.0F, 0.0F, 0.0F, 1
                ));
            }
        });
        return targets.size();
    }

    /** Emits a straight particle beam between two points coalesced into 1 flush per viewer. */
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
        double halfLength = Math.hypot(Math.hypot(x2 - x1, y2 - y1), z2 - z1) * 0.5D;
        List<Connection> targets = nearbyConnections(world, midX, midY, midZ, DEFAULT_RADIUS + halfLength);
        if (targets.isEmpty()) return 0;
        ParticleOptions options = CraftParticle.createParticleParam(particle, data);
        double inv = 1.0D / (safeSteps - 1);
        transport.runInFrame(() -> {
            for (int i = 0; i < safeSteps; i++) {
                double t = i * inv;
                packets.broadcastPacket(targets, new ClientboundLevelParticlesPacket(
                        options, false, false,
                        x1 + (x2 - x1) * t, y1 + (y2 - y1) * t, z1 + (z2 - z1) * t,
                        0.0F, 0.0F, 0.0F, 0.0F, 1
                ));
            }
        });
        return targets.size();
    }

    /** Emits a jittered spherical cloud using Moonrise {@link SimpleThreadUnsafeRandom} (zero CAS contention). */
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
        List<Connection> targets = nearbyConnections(world, centerX, centerY, centerZ, Math.max(DEFAULT_RADIUS, radius + 16.0D));
        if (targets.isEmpty()) return 0;
        ParticleOptions options = CraftParticle.createParticleParam(particle, data);
        SimpleThreadUnsafeRandom rng = new SimpleThreadUnsafeRandom(seed);
        int safePoints = Math.max(1, points);
        transport.runInFrame(() -> {
            for (int i = 0; i < safePoints; i++) {
                emitSpherePoint(targets, options, rng, centerX, centerY, centerZ, radius);
            }
        });
        return targets.size();
    }

    private void emitSpherePoint(
            List<Connection> targets,
            ParticleOptions options,
            SimpleThreadUnsafeRandom rng,
            double cx,
            double cy,
            double cz,
            double radius
    ) {
        double dx;
        double dy;
        double dz;
        do {
            dx = rng.nextDouble() * 2.0D - 1.0D;
            dy = rng.nextDouble() * 2.0D - 1.0D;
            dz = rng.nextDouble() * 2.0D - 1.0D;
        } while (dx * dx + dy * dy + dz * dz > 1.0D);
        packets.broadcastPacket(targets, new ClientboundLevelParticlesPacket(
                options, false, false, cx + dx * radius, cy + dy * radius, cz + dz * radius,
                0.0F, 0.0F, 0.0F, 0.0F, 1
        ));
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
