package com.aether.compat.craftengine;

import com.aether.gameplay.managedblock.ManagedBlockService;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.ProtectionVerdict;
import net.momirealms.craftengine.bukkit.api.event.CustomBlockAttemptPlaceEvent;
import net.momirealms.craftengine.bukkit.api.event.CustomBlockBreakEvent;
import net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent;
import net.momirealms.craftengine.bukkit.api.event.CustomBlockPlaceEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureAttemptPlaceEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureBreakEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureHitEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureInteractEvent;
import net.momirealms.craftengine.bukkit.api.event.FurniturePlaceEvent;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

/**
 * Package-private listener mapping all 9 CraftEngine block and furniture events to explicit
 * {@link CraftEngineAction} entries routed through {@link ProtectionService} and {@link ManagedBlockService}.
 */
final class CraftEngineGuardBridge implements Listener {

    @FunctionalInterface
    interface GuardCallback {
        boolean allow(Player player, Location location, CraftEngineAction action);
    }

    private final GuardCallback callback;

    CraftEngineGuardBridge(ProtectionService protection, ManagedBlockService managedBlocks) {
        this(protection, ManagedBreakChecker.from(managedBlocks));
    }

    CraftEngineGuardBridge(ProtectionService protection, ManagedBreakChecker managedChecker) {
        this((player, location, action) -> evaluateAgainstServices(protection, managedChecker, player, location, action));
    }

    CraftEngineGuardBridge(GuardCallback callback) {
        this.callback = callback;
    }

    boolean evaluate(Player player, Location location, CraftEngineAction action) {
        return callback.allow(player, location, action);
    }

    private static boolean evaluateAgainstServices(
            ProtectionService protection,
            ManagedBreakChecker managedChecker,
            Player player,
            Location location,
            CraftEngineAction action
    ) {
        if (action == CraftEngineAction.BLOCK_BREAK && !managedChecker.allowBreak(player, location)) {
            return false;
        }
        ProtectionVerdict verdict = protection.authorizeProviders(
                player, location, action.protectionAction(), action.isPreCheck()
        );
        if (!verdict.allowed()) {
            if (verdict.reason() != null) {
                player.sendActionBar(verdict.reason());
            }
            return false;
        }
        return true;
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockAttemptPlace(CustomBlockAttemptPlaceEvent event) {
        if (!evaluate(event.getPlayer(), event.location(), CraftEngineAction.BLOCK_ATTEMPT_PLACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockPlace(CustomBlockPlaceEvent event) {
        if (!evaluate(event.getPlayer(), event.location(), CraftEngineAction.BLOCK_PLACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockBreak(CustomBlockBreakEvent event) {
        if (!evaluate(event.getPlayer(), event.location(), CraftEngineAction.BLOCK_BREAK)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockInteract(CustomBlockInteractEvent event) {
        if (!evaluate(event.getPlayer(), event.location(), CraftEngineAction.BLOCK_INTERACT)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFurnitureAttemptPlace(FurnitureAttemptPlaceEvent event) {
        if (!evaluate(event.getPlayer(), event.location(), CraftEngineAction.FURNITURE_ATTEMPT_PLACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFurniturePlace(FurniturePlaceEvent event) {
        if (!evaluate(event.getPlayer(), event.location(), CraftEngineAction.FURNITURE_PLACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFurnitureHit(FurnitureHitEvent event) {
        if (!evaluate(event.getPlayer(), event.location(), CraftEngineAction.FURNITURE_HIT)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFurnitureBreak(FurnitureBreakEvent event) {
        if (!evaluate(event.getPlayer(), event.location(), CraftEngineAction.FURNITURE_BREAK)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFurnitureInteract(FurnitureInteractEvent event) {
        if (!evaluate(event.getPlayer(), event.location(), CraftEngineAction.FURNITURE_INTERACT)) {
            event.setCancelled(true);
        }
    }
}
