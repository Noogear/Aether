package com.aether.compat.craftengine;

import net.momirealms.craftengine.bukkit.api.event.CraftEngineReloadEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * Classloader-isolated CraftEngine reload listener forwarding {@code isFirstReload()}.
 */
final class CraftEngineReloadBridge implements Listener {

    @FunctionalInterface
    interface ReloadHandler {
        void onReload(boolean firstReload);
    }

    private final ReloadHandler handler;

    CraftEngineReloadBridge(ReloadHandler handler) {
        this.handler = handler;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCraftEngineReload(CraftEngineReloadEvent event) {
        handler.onReload(event.isFirstReload());
    }
}
