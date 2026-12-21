package com.aether.engine.item;

import net.momirealms.craftengine.bukkit.api.event.CraftEngineReloadEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * Classloader-isolated zero-reflection CraftEngine 26.10 reload listener
 * (never loaded unless {@code ExternalHooks.CRAFT_ENGINE.isEnabled()} is true).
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
