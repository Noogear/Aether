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

    /**
     * Engine-internal coarse spatial observer notified by {@code PlayerSpatialService} after
     * Netty pose state and chunk membership have already been updated.
     */
    interface SpatialObserver {
        default void onWorldReset(UUID playerId, UUID worldId) {}

        default void onChunkSent(UUID playerId, UUID worldId, int chunkX, int chunkZ) {}

        default void onChunkForgotten(UUID playerId, UUID worldId, int chunkX, int chunkZ) {}

        default void onPositionChanged(UUID playerId, UUID worldId, double x, double y, double z) {}

        default void onDisconnected(UUID playerId) {}
    }

    PlayerPacketObserver packetObserver();

    void addInternalObserver(SpatialObserver observer);

    void removeInternalObserver(SpatialObserver observer);

    boolean hasSentChunk(UUID playerId, Player player, UUID worldId, long chunkKey);

    double resolveX(UUID playerId, Player fallback);

    double resolveZ(UUID playerId, Player fallback);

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
