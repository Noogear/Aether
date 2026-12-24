package com.aether.gameplay.integration;

import net.momirealms.craftengine.bukkit.api.event.CustomBlockAttemptPlaceEvent;
import net.momirealms.craftengine.bukkit.api.event.CustomBlockPlaceEvent;
import net.momirealms.craftengine.bukkit.api.event.CustomBlockBreakEvent;
import net.momirealms.craftengine.bukkit.api.event.CustomBlockInteractEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureAttemptPlaceEvent;
import net.momirealms.craftengine.bukkit.api.event.FurniturePlaceEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureBreakEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureHitEvent;
import net.momirealms.craftengine.bukkit.api.event.FurnitureInteractEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

final class CraftEngineGuardBridge implements Listener {
    private final CraftEngineHook.Guard guard;

    CraftEngineGuardBridge(CraftEngineHook.Guard guard) { this.guard = guard; }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void check(CustomBlockAttemptPlaceEvent event) {
        if (!guard.allow(event.getPlayer(), event.location(), CraftEngineHook.Action.CUSTOM_PLACE)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void check(CustomBlockPlaceEvent event) {
        if (!guard.allow(event.getPlayer(), event.location(), CraftEngineHook.Action.CUSTOM_PLACE)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void check(CustomBlockBreakEvent event) {
        if (!guard.allow(event.getPlayer(), event.location(), CraftEngineHook.Action.CUSTOM_BREAK)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void check(CustomBlockInteractEvent event) {
        if (!guard.allow(event.getPlayer(), event.location(), CraftEngineHook.Action.CUSTOM_USE)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void check(FurnitureAttemptPlaceEvent event) {
        if (!guard.allow(event.getPlayer(), event.location(), CraftEngineHook.Action.FURNITURE_PLACE)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void check(FurniturePlaceEvent event) {
        if (!guard.allow(event.getPlayer(), event.location(), CraftEngineHook.Action.FURNITURE_PLACE)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void check(FurnitureBreakEvent event) {
        if (!guard.allow(event.getPlayer(), event.location(), CraftEngineHook.Action.FURNITURE_BREAK)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void check(FurnitureHitEvent event) {
        if (!guard.allow(event.getPlayer(), event.location(), CraftEngineHook.Action.FURNITURE_BREAK)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void check(FurnitureInteractEvent event) {
        if (!guard.allow(event.getPlayer(), event.location(), CraftEngineHook.Action.FURNITURE_USE)) event.setCancelled(true);
    }
}
