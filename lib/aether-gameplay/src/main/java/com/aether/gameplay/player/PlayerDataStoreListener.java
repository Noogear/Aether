package com.aether.gameplay.player;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;

import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * Pre-login warms bounded caches only. A connection that never reaches PLAY owns no online state.
 * Active play-phase quit cleanup is driven through {@code SessionRegistry}.
 */
record PlayerDataStoreListener(BiConsumer<UUID, String> preload) implements Listener {

    com.aether.core.kernel.ResourceScope.Registration register(org.bukkit.plugin.Plugin owner) {
        owner.getServer().getPluginManager().registerEvents(this, owner);
        return () -> org.bukkit.event.HandlerList.unregisterAll(this);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAsyncPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            preload.accept(event.getUniqueId(), event.getName());
        }
    }
}
