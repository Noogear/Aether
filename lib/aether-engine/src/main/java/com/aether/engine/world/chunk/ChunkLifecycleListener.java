package com.aether.engine.world.chunk;

import com.aether.core.spatial.PackedPos;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

/**
 * Package-private Bukkit chunk and world lifecycle adapter driving {@link AetherWorldManager}.
 */
final class ChunkLifecycleListener implements Listener {

    private final AetherWorldManager manager;

    ChunkLifecycleListener(AetherWorldManager manager) {
        this.manager = manager;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChunkLoad(ChunkLoadEvent event) {
        long key = PackedPos.packChunk(event.getChunk().getX(), event.getChunk().getZ());
        manager.onChunkLoad(event.getWorld().getUID(), key);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        long key = PackedPos.packChunk(event.getChunk().getX(), event.getChunk().getZ());
        manager.onChunkUnload(event.getWorld().getUID(), key);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        manager.unloadWorld(event.getWorld().getUID());
    }
}
