package com.aether.gameplay.common;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.KeyedCoalescer;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.hud.HudArbitrator;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BinaryOperator;
import java.util.function.Function;

/**
 * Shared batched/throttled player notification aggregator replacing per-plugin {@code *SellNotifier*}
 * and progress spam loops ({@code SINK-03}). Merges high-frequency per-player deltas lock-free via
 * {@link ConcurrentHashMap#merge} and delivers a single formatted Adventure {@link Component}
 * to chat or {@link HudArbitrator}.
 *
 * @param <A> immutable per-player accumulated summary type
 */
@ThreadSafe
public final class BatchedPlayerNotifier<A> implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(BatchedPlayerNotifier.class);

    /** Ready-to-use immutable numeric batch summary (e.g. auto-sell item count + minor currency earned). */
    public record NumericSummary(long count, long amount, int batches) {
        public static NumericSummary of(long count, long amount) {
            return new NumericSummary(count, amount, 1);
        }

        public NumericSummary merge(NumericSummary other) {
            return new NumericSummary(
                    Math.addExact(this.count, other.count),
                    Math.addExact(this.amount, other.amount),
                    this.batches + other.batches
            );
        }
    }

    private final BinaryOperator<A> merger;
    private final Function<A, @Nullable Component> formatter;
    private final BiConsumer<UUID, Component> delivery;
    private final ConcurrentHashMap<UUID, A> pending = new ConcurrentHashMap<>();
    private final AtomicReference<@Nullable KeyedCoalescer<Boolean>> flushTask = new AtomicReference<>();

    public BatchedPlayerNotifier(
            BinaryOperator<A> merger,
            Function<A, @Nullable Component> formatter,
            BiConsumer<UUID, Component> delivery
    ) {
        this.merger = Objects.requireNonNull(merger, "merger");
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.delivery = Objects.requireNonNull(delivery, "delivery");
    }

    /** Convenience factory for numeric count+amount summaries (auto-sell, minion loot, XP gain). */
    public static BatchedPlayerNotifier<NumericSummary> numeric(
            Function<NumericSummary, @Nullable Component> formatter,
            BiConsumer<UUID, Component> delivery
    ) {
        return new BatchedPlayerNotifier<>(NumericSummary::merge, formatter, delivery);
    }

    /** Delivery target sending formatted messages to the online player's chat. */
    public static BiConsumer<UUID, Component> chatDelivery() {
        return (playerId, message) -> {
            Player player = Bukkit.getServer() == null ? null : Bukkit.getPlayer(playerId);
            if (player != null) {
                player.sendMessage(message);
            }
        };
    }

    /** Delivery target routing formatted notifications into {@link HudArbitrator}'s prioritized ActionBar. */
    public static BiConsumer<UUID, Component> actionBarDelivery(
            HudArbitrator hud,
            Key sourceKey,
            int priority,
            long ttlMillis
    ) {
        Objects.requireNonNull(hud, "hud");
        Objects.requireNonNull(sourceKey, "sourceKey");
        return (playerId, message) -> hud.setActionBar(playerId, sourceKey, priority, message, ttlMillis);
    }

    /** Atomically records and merges a delta for {@code playerId} without blocking. */
    public void record(UUID playerId, A delta) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(delta, "delta");
        pending.merge(playerId, delta, merger);
        var timer = flushTask.get();
        if (timer != null && timer.pendingCount() == 0) timer.submit(true, this::flushAll);
    }

    /** The first notification in each batch starts one timer. Idle notifiers have no clock. */
    public void start(KeyedCoalescer.DelayScheduler scheduler, long flushIntervalMs) {
        if (flushIntervalMs < 50L) {
            throw new IllegalArgumentException("flushIntervalMs must be >= 50: " + flushIntervalMs);
        }
        var timer = new KeyedCoalescer<Boolean>(flushIntervalMs, KeyedCoalescer.Mode.COALESCE_LEADING, scheduler);
        var prev = flushTask.getAndSet(timer);
        if (prev != null) prev.close();
        if (!pending.isEmpty()) timer.submit(true, this::flushAll);
    }

    /** Subscribes quit cleanup onto {@link SessionRegistry}. */
    public Registration bindSessions(SessionRegistry sessions, com.aether.core.kernel.ResourceScope scope, boolean deliverPending) {
        Objects.requireNonNull(sessions, "sessions");
        Objects.requireNonNull(scope, "scope");
        return sessions.addListener(new SessionListener() {
            @Override
            public void onQuit(AetherSession session) {
                onPlayerQuit(session.playerId(), deliverPending);
            }
        }, scope);
    }

    /** Drains all currently pending player summaries and delivers non-null formatted messages. */
    public int flushAll() {
        if (pending.isEmpty()) {
            return 0;
        }
        int delivered = 0;
        for (UUID playerId : pending.keySet()) {
            try {
                if (flushPlayer(playerId)) delivered++;
            } catch (RuntimeException failure) {
                LOGGER.error("Failed delivering batched notification to {}", playerId, failure);
            }
        }
        return delivered;
    }

    /** Atomically drains and delivers any pending summary for a single player. */
    public boolean flushPlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        A summary = pending.remove(playerId);
        if (summary == null) {
            return false;
        }
        Component message = formatter.apply(summary);
        if (message == null) {
            return false;
        }
        delivery.accept(playerId, message);
        return true;
    }

    /** Cleans up pending state on player disconnect, optionally delivering the final batch first. */
    public void onPlayerQuit(UUID playerId, boolean deliverPending) {
        Objects.requireNonNull(playerId, "playerId");
        if (deliverPending) {
            flushPlayer(playerId);
        } else {
            pending.remove(playerId);
        }
    }

    public int pendingPlayerCount() {
        return pending.size();
    }

    @Override
    public void close() {
        var prev = flushTask.getAndSet(null);
        if (prev != null) {
            prev.close();
        }
        pending.clear();
    }
}
