package com.aether.sky.api;

import org.bukkit.entity.Player;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Resizes aligned island bounds and displays a temporary proposed boundary. */
public interface IslandGeometryService {
    CompletableFuture<Island> setSizeChunks(UUID islandId, int sizeChunks);
    CompletableFuture<Island> setSizeChunks(Island expected, int sizeChunks, UUID actor,
                                              com.aether.core.db.SqlSession.SqlVoidWork onCommit);
    void preview(Player viewer, Island island, int sizeChunks);
}
