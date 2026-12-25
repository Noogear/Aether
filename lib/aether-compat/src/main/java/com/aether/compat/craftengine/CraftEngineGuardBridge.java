package com.aether.compat.craftengine;

import com.aether.gameplay.managedblock.ManagedBlockService;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.gameplay.protection.ProtectionService;
import com.aether.gameplay.protection.ProtectionVerdict;
import net.momirealms.craftengine.bukkit.api.event.CraftEngineReloadEvent;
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
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

/**
 * Package-private listener routing all 9 CraftEngine block/furniture events through explicit
 * pre-check vs commit authorization and forwarding CraftEngine reload notifications.
 */
final class CraftEngineGuardBridge implements Listener {

    private final ProtectionService protection;
    private final BiPredicate<Player, Location> managedChecker;
    private final @Nullable Consumer<Boolean> onReload;

    CraftEngineGuardBridge(
            ProtectionService protection,
            ManagedBlockService managedBlocks,
            @Nullable Consumer<Boolean> onReload
    ) {
        this(protection, breakChecker(managedBlocks), onReload);
    }

    CraftEngineGuardBridge(
            ProtectionService protection,
            BiPredicate<Player, Location> managedChecker,
            @Nullable Consumer<Boolean> onReload
    ) {
        this.protection = Objects.requireNonNull(protection, "protection");
        this.managedChecker = Objects.requireNonNull(managedChecker, "managedChecker");
        this.onReload = onReload;
    }

    static BiPredicate<Player, Location> breakChecker(ManagedBlockService managedBlocks) {
        Objects.requireNonNull(managedBlocks, "managedBlocks");
        return (player, location) -> {
            World world = location.getWorld();
            return world == null
                    || !managedBlocks.isProtected(world.getUID(), location.getBlockX(), location.getBlockY(), location.getBlockZ())
                    || managedBlocks.canPlayerBreak(player, location.getBlock());
        };
    }

    boolean checkPre(Player player, Location location, ProtectionAction action) {
        return evaluate(player, location, action, true);
    }

    boolean checkCommit(Player player, Location location, ProtectionAction action) {
        return evaluate(player, location, action, false);
    }

    private boolean evaluate(Player player, Location location, ProtectionAction action, boolean preCheck) {
        if (!preCheck && action == ProtectionAction.CUSTOM_BLOCK_BREAK && !managedChecker.test(player, location)) {
            return false;
        }
        ProtectionVerdict verdict = protection.authorizeProviders(player, location, action, preCheck);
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
        if (!checkPre(event.getPlayer(), event.location(), ProtectionAction.CUSTOM_BLOCK_PLACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockPlace(CustomBlockPlaceEvent event) {
        if (!checkCommit(event.getPlayer(), event.location(), ProtectionAction.CUSTOM_BLOCK_PLACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockBreak(CustomBlockBreakEvent event) {
        if (!checkCommit(event.getPlayer(), event.location(), ProtectionAction.CUSTOM_BLOCK_BREAK)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onBlockInteract(CustomBlockInteractEvent event) {
        if (!checkCommit(event.getPlayer(), event.location(), ProtectionAction.CUSTOM_BLOCK_INTERACT)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFurnitureAttemptPlace(FurnitureAttemptPlaceEvent event) {
        if (!checkPre(event.getPlayer(), event.location(), ProtectionAction.FURNITURE_PLACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFurniturePlace(FurniturePlaceEvent event) {
        if (!checkCommit(event.getPlayer(), event.location(), ProtectionAction.FURNITURE_PLACE)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFurnitureHit(FurnitureHitEvent event) {
        if (!checkPre(event.getPlayer(), event.location(), ProtectionAction.FURNITURE_BREAK)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFurnitureBreak(FurnitureBreakEvent event) {
        if (!checkCommit(event.getPlayer(), event.location(), ProtectionAction.FURNITURE_BREAK)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onFurnitureInteract(FurnitureInteractEvent event) {
        if (!checkCommit(event.getPlayer(), event.location(), ProtectionAction.FURNITURE_INTERACT)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onCraftEngineReload(CraftEngineReloadEvent event) {
        if (onReload != null) {
            onReload.accept(event.isFirstReload());
        }
    }
}
