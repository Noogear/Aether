package com.aether.gameplay.integration;

import net.momirealms.craftengine.bukkit.api.event.CraftEngineReloadEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * Classloader-isolated CraftEngine 26.10 reload listener
 * (never loaded unless CraftEngine is enabled).
 */
final class CraftEngineReloadBridge implements Listener {

    private final Runnable onReload;

    CraftEngineReloadBridge(Runnable onReload) {
        this.onReload = onReload;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCraftEngineReload(CraftEngineReloadEvent event) {
        onReload.run();
    }
}
