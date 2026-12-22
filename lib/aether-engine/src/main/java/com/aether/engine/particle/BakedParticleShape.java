package com.aether.engine.particle;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.RegionThreadOnly;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.internal.CompiledPacketFrame;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.spatial.NearbyPlayerQuery;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.bukkit.World;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reusable, pre-baked static particle shape backed by a single pooled {@link CompiledPacketFrame}.
 * Repeating {@link #emit(World)} replays pre-encoded bytes with zero geometry math, zero packet
 * allocation, and zero serialization. Own via {@code ResourceScope} or close when retired.
 */
@ThreadSafe
public final class BakedParticleShape implements AutoCloseable {

    private final NativePacketAccess packets;
    private final double centerX;
    private final double centerY;
    private final double centerZ;
    private final double viewRadius;
    private final int pointCount;
    private final @Nullable CompiledPacketFrame compiled;
    private final @Nullable List<Packet<? super ClientGamePacketListener>> fallbackPackets;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    BakedParticleShape(
            NativePacketAccess packets,
            double centerX, double centerY, double centerZ,
            double viewRadius,
            List<Packet<? super ClientGamePacketListener>> batch
    ) {
        this.packets = packets;
        this.centerX = centerX;
        this.centerY = centerY;
        this.centerZ = centerZ;
        this.viewRadius = viewRadius;
        this.pointCount = batch.size();
        CompiledPacketFrame preEncoded = packets.preEncodeBatch(batch, false);
        this.compiled = preEncoded;
        this.fallbackPackets = preEncoded == null ? List.copyOf(batch) : null;
    }

    /** Replays this pre-baked particle shape to all players within {@link #viewRadius()}. */
    @HotPath
    @RegionThreadOnly
    public int emit(World world) {
        Objects.requireNonNull(world, "world");
        if (closed.get() || pointCount == 0) return 0;
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            NearbyPlayerQuery.forEachWithinRadius(world, centerX, centerY, centerZ, viewRadius, player -> {
                Connection conn = packets.resolveConnection(player);
                if (conn != null && packets.isPlayReady(conn)) targets.add(conn);
            });
            int count = targets.size();
            if (count == 0) return 0;
            if (compiled != null) {
                return packets.broadcastCompiled(targets, compiled) ? count : 0;
            }
            if (fallbackPackets != null && !closed.get()) {
                packets.broadcastPacketBatch(targets, fallbackPackets);
                return count;
            }
            return 0;
        } finally {
            packets.releaseConnectionScratch(targets);
        }
    }

    public int pointCount() { return pointCount; }
    public double centerX() { return centerX; }
    public double centerY() { return centerY; }
    public double centerZ() { return centerZ; }
    public double viewRadius() { return viewRadius; }
    public boolean isClosed() { return closed.get(); }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && compiled != null) {
            compiled.close();
        }
    }
}
