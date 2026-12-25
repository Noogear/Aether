package com.aether.engine.internal;

import com.aether.core.loop.ShardedEventLoopGroup;
import net.minecraft.network.Connection;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Engine-internal bridge exposing lock-free player spatial state and Netty packet fan-out from
 * {@code com.aether.engine.spatial.PlayerSpatialService} to sibling {@code aether-engine} subsystems.
 */
public interface SpatialTrackAccess {

    @FunctionalInterface
    interface TrackedViewerVisitor {
        void visit(UUID playerId, @Nullable Player player, @Nullable Connection connection, double distanceSq);
    }

    PlayerPacketObserver packetObserver();

    void addInternalObserver(PlayerPacketObserver observer);

    void removeInternalObserver(PlayerPacketObserver observer);

    boolean hasSentChunk(UUID playerId, @Nullable Player player, UUID worldId, long chunkKey);

    double resolveX(UUID playerId, @Nullable Player fallback);

    double resolveY(UUID playerId, @Nullable Player fallback);

    double resolveZ(UUID playerId, @Nullable Player fallback);

    @Nullable UUID worldIdOf(UUID playerId);

    @Nullable Player playerOf(UUID playerId);

    @Nullable Connection connectionOf(UUID playerId);

    void forEachTrackedInRadius(UUID worldId, double x, double z, double radiusBlocks, Consumer<UUID> visitor);

    void forEachTrackedIn3DRadius(
            UUID worldId, double cx, double cy, double cz, double radiusBlocks, TrackedViewerVisitor visitor
    );

    long topologyVersion();

    boolean isTracked(UUID playerId);

    ShardedEventLoopGroup eventLoops();
}
