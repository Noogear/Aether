package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.gameplay.economy.CurrencyId;
import org.bukkit.Bukkit;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/** Bukkit lifecycle, mutation, and pre-operation events published by AetherSky on the global region thread. */
@ThreadSafe
public final class SkyEvents {
    private SkyEvents() {}

    /** Fired once the Sky runtime finishes startup recovery and enters active serving mode. */
    @ThreadSafe
    public static final class Ready extends Event {
        private static final HandlerList HANDLERS = new HandlerList();
        private final SkyService sky;

        public Ready(SkyService sky) {
            super(Bukkit.getServer() != null && !Bukkit.isPrimaryThread());
            this.sky = Objects.requireNonNull(sky, "sky");
        }

        public SkyService sky() { return sky; }
        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    /** Post-commit island lifecycle or domain mutation notification fired on the global region thread. */
    @ThreadSafe
    public static final class Changed extends Event {
        /** Domain mutation category emitted after state commit. */
        public enum Kind {
            CREATE, RESET, DELETE, PURGE, RESTORE, RESIZE, RENAME, TRANSFER, TEAM, SETTINGS, GROWTH, BIOME, PORTAL
        }

        private static final HandlerList HANDLERS = new HandlerList();
        private final @Nullable Island before;
        private final Island island;
        private final Kind kind;
        private final @Nullable UUID actor;

        public Changed(Island island, Kind kind, @Nullable UUID actor) {
            this(null, island, kind, actor);
        }

        public Changed(@Nullable Island before, Island island, Kind kind, @Nullable UUID actor) {
            super(Bukkit.getServer() != null && !Bukkit.isPrimaryThread());
            this.before = before;
            this.island = Objects.requireNonNull(island, "island");
            this.kind = Objects.requireNonNull(kind, "kind");
            this.actor = actor;
        }

        public @Nullable Island before() { return before; }
        public Island island() { return island; }
        public Kind kind() { return kind; }
        public @Nullable UUID actor() { return actor; }
        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }

    /** Cancellable pre-operation event fired on the global region thread before any debit executes. */
    public static final class Operation extends Event implements Cancellable {
        private static final HandlerList HANDLERS = new HandlerList();
        private final String operation;
        private final UUID player;
        private final @Nullable Island island;
        private final CurrencyId currency;
        private final long amountMinor;
        private final String reason;
        private boolean cancelled;
        private @Nullable String cancelReason;

        public Operation(
                String operation, UUID player, @Nullable Island island,
                CurrencyId currency, long amountMinor, String reason
        ) {
            super(Bukkit.getServer() != null && !Bukkit.isPrimaryThread());
            if (amountMinor < 0L) throw new IllegalArgumentException("amountMinor must be >= 0");
            this.operation = Objects.requireNonNull(operation, "operation");
            this.player = Objects.requireNonNull(player, "player");
            this.island = island;
            this.currency = Objects.requireNonNull(currency, "currency");
            this.amountMinor = amountMinor;
            this.reason = Objects.requireNonNull(reason, "reason");
        }

        public String operation() { return operation; }
        public UUID player() { return player; }
        public @Nullable Island island() { return island; }
        public CurrencyId currency() { return currency; }
        public long amountMinor() { return amountMinor; }
        public String reason() { return reason; }
        public @Nullable String cancelReason() { return cancelReason; }

        public void cancel(String reason) {
            this.cancelled = true;
            this.cancelReason = reason;
        }

        @Override public boolean isCancelled() { return cancelled; }
        @Override public void setCancelled(boolean cancel) {
            this.cancelled = cancel;
            if (!cancel) this.cancelReason = null;
        }
        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }
}
