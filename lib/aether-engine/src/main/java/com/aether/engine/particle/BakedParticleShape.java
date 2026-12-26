package com.aether.engine.particle;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.internal.CompiledPacketFrame;
import com.aether.engine.internal.NativePacketAccess;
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
 * with optional per-viewer filtering, unused global budget refund, and shard-offloaded {@link #emitAsync}.
 */
@ThreadSafe
public final class BakedParticleShape implements AutoCloseable {

    private final ParticleDispatcher.Env env;
    private final ParticleBudget.Priority priority;
    private final double x;
    private final double y;
    private final double z;
    private final double viewRadius;
    private final int pointCount;
    private final @Nullable CompiledPacketFrame compiled;
    private final @Nullable List<Packet<? super ClientGamePacketListener>> fallbackPackets;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    BakedParticleShape(
            ParticleDispatcher.Env env,
            ParticleBudget.Priority priority,
            double x, double y, double z, double viewRadius,
            List<Packet<? super ClientGamePacketListener>> batch
    ) {
        this.env = env;
        this.priority = priority;
        this.x = x;
        this.y = y;
        this.z = z;
        this.viewRadius = viewRadius;
        this.pointCount = batch.size();
        CompiledPacketFrame preEncoded = env.packets().preEncodeBatch(batch, false);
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
        ParticleBudget budget = env.budget();
        if (closed.get() || pointCount == 0 || !budget.allowsPriority(priority)) return 0;
        long bucket = budget.activeBucket();
        if (budget.reserveGlobal(priority, pointCount, pointCount, bucket) == 0) return 0;
        NativePacketAccess packets = env.packets();
        List<Connection> targets = packets.borrowConnectionScratch();
        try {
            ParticleDispatcher.fillNearby(
                    env, priority, pointCount, bucket, worldId, x, y, z, viewRadius, viewerFilter, targets
            );
            int count = targets.size();
            if (count == 0) {
                budget.refundGlobal(bucket, pointCount);
                return 0;
            }
            if (compiled != null) {
                return packets.broadcastCompiled(targets, compiled) ? count : 0;
            }
            if (fallbackPackets != null && !closed.get()) {
                packets.broadcastPacketBatch(targets, fallbackPackets);
                return count;
            }
            budget.refundGlobal(bucket, pointCount);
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
        ParticleDispatcher.dispatchOnShard(env.packets(), x, z, () -> emit(worldId, viewerFilter));
    }

    public int pointCount() { return pointCount; }
    public double centerX() { return x; }
    public double centerY() { return y; }
    public double centerZ() { return z; }
    public double viewRadius() { return viewRadius; }
    public boolean isClosed() { return closed.get(); }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && compiled != null) {
            compiled.close();
        }
    }
}
