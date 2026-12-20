package com.aether.engine.spatial;

import java.util.UUID;

/**
 * Off-main-thread listener for player movement, world transitions, chunk visibility, and disconnects
 * dispatched on the player's deterministic {@code ShardedEventLoop} shard (zero {@code PlayerMoveEvent}).
 */
public interface PlayerSpatialListener {

    default void onPositionChanged(PlayerSpatialSnapshot snapshot) {}

    default void onChunkLoaded(UUID playerId, UUID worldId, int chunkX, int chunkZ) {}

    default void onChunkUnloaded(UUID playerId, UUID worldId, int chunkX, int chunkZ) {}

    default void onWorldReset(UUID playerId, UUID worldId) {}

    default void onDisconnected(UUID playerId) {}
}
