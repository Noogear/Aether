package com.aether.gameplay.player;

import net.kyori.adventure.key.Key;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerHideEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerShowEntityEvent;

/**
 * Package-private Bukkit event adapter updating {@link PlayerVisibilityService} snapshots.
 */
final class PlayerVisibilityListener implements Listener {

    private static final Key INVISIBILITY_EFFECT_KEY = Key.key("minecraft", "invisibility");

    private final PlayerVisibilityService service;

    PlayerVisibilityListener(PlayerVisibilityService service) {
        this.service = service;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player joiner = event.getPlayer();
        service.syncFromEntityThread(joiner);
        service.reconcileViewerAgainstVanished(joiner);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onHideEntity(PlayerHideEntityEvent event) {
        if (event.getEntity() instanceof Player target) {
            service.recordHidden(event.getPlayer().getUniqueId(), target.getUniqueId());
            service.syncVanishedMetadataIfOwned(target);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onShowEntity(PlayerShowEntityEvent event) {
        if (event.getEntity() instanceof Player target) {
            service.recordShown(event.getPlayer().getUniqueId(), target.getUniqueId());
            service.syncVanishedMetadataIfOwned(target);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        service.setSpectator(event.getPlayer().getUniqueId(), event.getNewGameMode() == GameMode.SPECTATOR);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPotionEffect(EntityPotionEffectEvent event) {
        if (event.getEntity() instanceof Player player
                && INVISIBILITY_EFFECT_KEY.equals(event.getModifiedType().key())) {
            service.setInvisible(player.getUniqueId(), event.getNewEffect() != null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        service.forgetPlayer(event.getPlayer().getUniqueId());
    }
}
