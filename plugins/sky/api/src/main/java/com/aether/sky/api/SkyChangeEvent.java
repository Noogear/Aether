package com.aether.sky.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** A committed island change dispatched on the global scheduler. */
public final class SkyChangeEvent extends Event {
    /** Publication reasons used by map, growth and quest integrations. */
    public enum Kind { CREATE, RESET, DELETE, PURGE, RESTORE, RESIZE, RENAME, TRANSFER, TEAM, SETTINGS, GROWTH, BIOME, PORTAL }

    private static final HandlerList HANDLERS = new HandlerList();
    private final Island island;
    private final Kind kind;

    public SkyChangeEvent(Island island, Kind kind) {
        this.island = island;
        this.kind = kind;
    }

    public Island island() { return island; }
    public Kind kind() { return kind; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
