package com.aether.engine.session;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * Single centralized Bukkit listener feeding join, world-switch, and quit events into
 * {@link SessionRegistry}.
 */
final class SessionLifecycleListener implements Listener {

    private final SessionRegistry registry;

    SessionLifecycleListener(SessionRegistry registry) {
        this.registry = registry;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        registry.attachPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        registry.onWorldChanged(event.getPlayer(), event.getFrom().getUID());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        registry.detachPlayer(event.getPlayer().getUniqueId());
    }
}
