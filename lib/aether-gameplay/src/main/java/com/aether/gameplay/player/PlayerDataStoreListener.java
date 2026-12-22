package com.aether.gameplay.player;

import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.UUID;

/**
 * Package-private Bukkit login/quit event adapter for {@link PlayerDataStore}.
 */
final class PlayerDataStoreListener<T> implements Listener {

    private final PlayerDataStore<T> store;

    PlayerDataStoreListener(PlayerDataStore<T> store) {
        this.store = store;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onAsyncPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            store.preloadPlayer(event.getUniqueId(), event.getName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onConnectionClose(PlayerConnectionCloseEvent event) {
        UUID id = event.getPlayerUniqueId();
        if (Bukkit.getServer() == null || Bukkit.getPlayer(id) == null) {
            store.releasePlayer(id);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        store.ensureOnlineLoadedAsync(event.getPlayer().getUniqueId(), event.getPlayer().getName());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        store.releasePlayer(event.getPlayer().getUniqueId());
    }
}
