package com.aether.engine.particle;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.internal.CompiledPacketFrame;
import com.aether.engine.internal.NativePacketAccess;
import com.aether.engine.internal.SpatialTrackAccess;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * Reusable, pre-baked static particle shape backed by a single pooled {@link CompiledPacketFrame}.
 * Safe to replay from any thread (including engine shards) via lock-free spatial viewer lookup,
 * with optional per-viewer filtering and shard-offloaded {@link #emitAsync} dispatch.
 */
@ThreadSafe
public final class BakedParticleShape implements AutoCloseable {

    private final NativePacketAccess packets;
    private final SpatialTrackAccess spatial;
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
            SpatialTrackAccess spatial,
            double centerX, double centerY, double centerZ,
            double viewRadius,
            List<Packet<? super ClientGamePacketListener>> batch
    ) {
        this.packets = packets;
        this.spatial = spatial;
        this.centerX = centerX;
        this.centerY = centerY;
        this.centerZ = centerZ;
        this.viewRadius = viewRadius;
        this.pointCount = batch.size();
        CompiledPacketFrame preEncoded = packets.preEncodeBatch(batch, false);
        this.compiled = preEncoded;
        this.fallbackPackets = preEncoded == null ? List.copyOf(batch) : null;
    }

    /** Replays this pre-baked shape immediately on the caller thread to viewers within {@link #viewRadius()}. */
    @HotPath
    public int emit(World world) {
        return emit(Objects.requireNonNull(world, "world").getUID(), null);
    }

    /** Replays this pre-baked shape immediately on the caller thread to viewers in {@code worldId}. */
    @HotPath
    public int emit(UUID worldId) {
        return emit(worldId, null);
    }

    /** Replays this pre-baked shape immediately to viewers matching {@code viewerFilter} within {@link #viewRadius()}. */
    @HotPath
    public int emit(UUID worldId, @Nullable Predicate<Player> viewerFilter) {
        Objects.requireNonNull(worldId, "worldId");
        if (closed.get() || pointCount == 0) return 0;
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            ParticleDispatcher.fillNearby(packets, spatial, worldId, centerX, centerY, centerZ, viewRadius, viewerFilter, targets);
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

    /** Offloads viewer lookup and replay onto an engine shard (runs inline when already on a shard). */
    @HotPath
    public void emitAsync(World world) {
        emitAsync(Objects.requireNonNull(world, "world").getUID(), null);
    }

    /** Offloads viewer lookup and replay onto an engine shard (runs inline when already on a shard). */
    @HotPath
    public void emitAsync(UUID worldId, @Nullable Predicate<Player> viewerFilter) {
        Objects.requireNonNull(worldId, "worldId");
        if (closed.get() || pointCount == 0) return;
        ParticleDispatcher.dispatchOnShard(packets, centerX, centerZ, () -> emit(worldId, viewerFilter));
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
