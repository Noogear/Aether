package com.aether.sky.api;

import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** Cancellable expense authorization before any ledger debit or associated island mutation. */
public final class SkyOperationEvent extends Event implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();
    private final UUID operation;
    private final UUID player;
    private final @Nullable UUID island;
    private final long amount;
    private final String reason;
    private boolean cancelled;

    public SkyOperationEvent(UUID operation, UUID player, @Nullable UUID island, long amount, String reason) {
        this.operation = operation;
        this.player = player;
        this.island = island;
        this.amount = amount;
        this.reason = reason;
    }
    public UUID operation() { return operation; }
    public UUID player() { return player; }
    public @Nullable UUID island() { return island; }
    public long amountMinor() { return amount; }
    public String reason() { return reason; }
    @Override public boolean isCancelled() { return cancelled; }
    @Override public void setCancelled(boolean cancel) { cancelled = cancel; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
