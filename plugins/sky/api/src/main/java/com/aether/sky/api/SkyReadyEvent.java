package com.aether.sky.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** Signals that the world's grid and persisted permission ids are available. */
public final class SkyReadyEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final SkyService sky;

    public SkyReadyEvent(SkyService sky) { this.sky = sky; }
    public SkyService sky() { return sky; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
