package com.aether.engine.spatial;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.PlayerPacketObserver;
import com.aether.engine.internal.SpatialTrackAccess;
import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Package-private {@link SpatialTrackAccess} bridge exposing lock-free player spatial lookups and
 * chunk radius traversal from {@link PlayerSpatialService} to sibling {@code aether-engine} subsystems.
 */
final class SpatialTrackBridge implements SpatialTrackAccess {

    private final PlayerSpatialService service;
    private final Map<UUID, PlayerSpatialRecord> records;
    private final PlayerChunkIndex chunkIndex;
    private final Set<PlayerPacketObserver> internalObservers;
    private final PlayerPacketObserver nettyObserver;
    private final ShardedEventLoopGroup loops;

    SpatialTrackBridge(
            PlayerSpatialService service,
            Map<UUID, PlayerSpatialRecord> records,
            PlayerChunkIndex chunkIndex,
            Set<PlayerPacketObserver> internalObservers,
            PlayerPacketObserver nettyObserver,
            ShardedEventLoopGroup loops
    ) {
        this.service = service;
        this.records = records;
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
    public double resolveX(UUID playerId, @Nullable Player fallback) {
        return PlayerSpatialRecord.resolveX(records.get(playerId), fallback);
    }

    @Override
    public double resolveZ(UUID playerId, @Nullable Player fallback) {
        return PlayerSpatialRecord.resolveZ(records.get(playerId), fallback);
    }

    @Override
    public boolean isTracked(UUID playerId) {
        return service.isTracked(playerId);
    }

    @Override
    public boolean hasSentChunk(UUID playerId, @Nullable Player player, UUID worldId, long chunkKey) {
        PlayerSpatialRecord rec = records.get(playerId);
        return rec != null && !rec.disconnected
                ? rec.hasSentChunk(worldId, chunkKey)
                : PlayerSpatialRecord.moonriseHasSentChunk(player, worldId, chunkKey);
    }

    @Override
    public @Nullable UUID worldIdOf(UUID playerId) {
        PlayerSpatialRecord rec = records.get(playerId);
        return rec != null && !rec.disconnected ? rec.worldId : null;
    }

    @Override
    public @Nullable Player playerOf(UUID playerId) {
        PlayerSpatialRecord rec = records.get(playerId);
        return rec != null && !rec.disconnected ? rec.player : null;
    }

    @Override
    public @Nullable Connection connectionOf(UUID playerId) {
        PlayerSpatialRecord rec = records.get(playerId);
        return rec != null && !rec.disconnected ? rec.connection : null;
    }

    @Override
    public List<UUID> trackedPlayersInWorld(UUID worldId) {
        List<UUID> out = new ArrayList<>();
        for (PlayerSpatialRecord rec : records.values()) {
            if (!rec.disconnected && worldId.equals(rec.worldId)) out.add(rec.playerId);
        }
        return out;
    }
}
