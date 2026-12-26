package com.aether.gameplay.player;

import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;

import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Shared pre-login and abandoned connection lifecycle for player data.
 * Active play-phase quit cleanup is driven through {@code SessionRegistry}.
 */
record PlayerDataStoreListener(BiConsumer<UUID, String> preload, Consumer<UUID> release) implements Listener {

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

    @EventHandler(priority = EventPriority.MONITOR)
    public void onConnectionClose(PlayerConnectionCloseEvent event) {
        UUID id = event.getPlayerUniqueId();
        if (Bukkit.getServer() == null || Bukkit.getPlayer(id) == null) {
            release.accept(id);
        }
    }
}
