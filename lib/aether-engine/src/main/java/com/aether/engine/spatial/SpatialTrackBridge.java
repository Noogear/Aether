package com.aether.engine.spatial;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Package-private {@link SpatialTrackAccess} bridge exposing lock-free player spatial lookups and
 * chunk radius traversal from {@link PlayerSpatialService} to sibling {@code aether-engine} subsystems.
 */
final class SpatialTrackBridge implements SpatialTrackAccess {

    private final PlayerSpatialService service;
    private final SessionRegistry sessions;
    private final SessionKey<PlayerSpatialRecord> spatialKey;
    private final PlayerChunkIndex chunkIndex;
    private final Set<PlayerPacketObserver> internalObservers;
    private final PlayerPacketObserver nettyObserver;
    private final ShardedEventLoopGroup loops;

    SpatialTrackBridge(
            PlayerSpatialService service,
            SessionRegistry sessions,
            SessionKey<PlayerSpatialRecord> spatialKey,
            PlayerChunkIndex chunkIndex,
            Set<PlayerPacketObserver> internalObservers,
            PlayerPacketObserver nettyObserver,
            ShardedEventLoopGroup loops
    ) {
        this.service = service;
        this.sessions = sessions;
        this.spatialKey = spatialKey;
        this.chunkIndex = chunkIndex;
        this.internalObservers = internalObservers;
        this.nettyObserver = nettyObserver;
        this.loops = loops;
    }

    @Override
    public PlayerPacketObserver packetObserver() {
        return nettyObserver;
    }

    @Override
    public void addInternalObserver(PlayerPacketObserver observer) {
        internalObservers.add(observer);
    }

    @Override
    public void removeInternalObserver(PlayerPacketObserver observer) {
        internalObservers.remove(observer);
    }

    @Override
    public ShardedEventLoopGroup eventLoops() {
        return loops;
    }

    @Override
    public long topologyVersion() {
        return chunkIndex.topologyVersion();
    }

    @Override
    public void forEachTrackedInRadius(UUID worldId, double x, double z, double radius, Consumer<UUID> visitor) {
        chunkIndex.forEachInRadius(worldId, x, z, radius, visitor);
    }

    @Override
    public void forEachTrackedIn3DRadius(
            UUID worldId, double cx, double cy, double cz, double radius, TrackedViewerVisitor visitor
    ) {
        double maxDistSq = radius * radius;
        chunkIndex.forEachRecordInRadius(worldId, cx, cz, radius, rec -> {
            if (rec.disconnected) return;
            double distSq = rec.distanceSquared3D(cx, cy, cz);
            if (distSq <= maxDistSq) {
                visitor.visit(rec.playerId, rec.player, rec.connection, distSq);
            }
        });
    }

    @Override
    public double resolveX(UUID playerId, @Nullable Player fallback) {
        return PlayerSpatialRecord.resolveX(recordOf(playerId), fallback);
    }

    @Override
    public double resolveY(UUID playerId, @Nullable Player fallback) {
        return PlayerSpatialRecord.resolveY(recordOf(playerId), fallback);
    }

    @Override
    public double resolveZ(UUID playerId, @Nullable Player fallback) {
        return PlayerSpatialRecord.resolveZ(recordOf(playerId), fallback);
    }

    @Override
    public boolean isTracked(UUID playerId) {
        return service.isTracked(playerId);
    }

    @Override
    public boolean hasSentChunk(UUID playerId, @Nullable Player player, UUID worldId, long chunkKey) {
        PlayerSpatialRecord rec = recordOf(playerId);
        return rec != null && !rec.disconnected
                ? rec.hasSentChunk(worldId, chunkKey)
                : PlayerSpatialRecord.moonriseHasSentChunk(player, worldId, chunkKey);
    }

    @Override
    public @Nullable UUID worldIdOf(UUID playerId) {
        PlayerSpatialRecord rec = recordOf(playerId);
        return rec != null && !rec.disconnected ? rec.worldId : null;
    }

    @Override
    public @Nullable Player playerOf(UUID playerId) {
        PlayerSpatialRecord rec = recordOf(playerId);
        return rec != null && !rec.disconnected ? rec.player : null;
    }

    @Override
    public @Nullable Connection connectionOf(UUID playerId) {
        PlayerSpatialRecord rec = recordOf(playerId);
        return rec != null && !rec.disconnected ? rec.connection : null;
    }

    private @Nullable PlayerSpatialRecord recordOf(UUID playerId) {
        AetherSession session = sessions.find(playerId);
        return session != null ? session.get(spatialKey) : null;
    }
}
