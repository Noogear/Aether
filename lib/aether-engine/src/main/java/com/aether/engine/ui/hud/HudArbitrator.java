package com.aether.engine.ui.hud;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.AetherScheduler;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Multi-plugin per-player HUD arbitrator managing prioritized ActionBar layers (with automatic
 * expiration fallback and anti-fade heartbeat) and dirty-coalesced Adventure {@link BossBar}
 * slots capped per player to prevent cross-plugin HUD collisions.
 */
@ThreadSafe
public final class HudArbitrator implements AutoCloseable {

    public static final int DEFAULT_MAX_VISIBLE_BOSSBARS = 3;
    private static final long HEARTBEAT_TICKS = 10L;

    /** Immutable specification for a keyed BossBar slot ({@code ttlMillis <= 0} means persistent). */
    public record BossBarSpec(
            int priority,
            Component title,
            float progress,
            BossBar.Color color,
            BossBar.Overlay overlay,
            long ttlMillis
    ) {
        public BossBarSpec {
            Objects.requireNonNull(title, "title");
            Objects.requireNonNull(color, "color");
            Objects.requireNonNull(overlay, "overlay");
            progress = Float.isFinite(progress) ? Math.max(0.0F, Math.min(1.0F, progress)) : 0.0F;
        }
    }

    private final int maxVisibleBossBars;
    private final LongSupplier nanoClock;
    private final HudPlayerState.HudSink sink;
    private final ConcurrentHashMap<UUID, HudPlayerState> players = new ConcurrentHashMap<>();
    private final AtomicReference<@Nullable Registration> ticker = new AtomicReference<>();
    private final LifecycleListener lifecycleListener = new LifecycleListener();

    public HudArbitrator() { this(DEFAULT_MAX_VISIBLE_BOSSBARS); }
    public HudArbitrator(int maxVisibleBossBars) { this(maxVisibleBossBars, System::nanoTime, LiveHudSink.INSTANCE); }

    HudArbitrator(int maxVisibleBossBars, LongSupplier nanoClock, HudPlayerState.HudSink sink) {
        if (maxVisibleBossBars < 1) throw new IllegalArgumentException("maxVisibleBossBars must be >= 1: " + maxVisibleBossBars);
        this.maxVisibleBossBars = maxVisibleBossBars;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.sink = Objects.requireNonNull(sink, "sink");
    }

    public void start(AetherScheduler scheduler) {
        Objects.requireNonNull(scheduler, "scheduler");
        Registration prev = ticker.getAndSet(scheduler.runGlobalRepeating(HEARTBEAT_TICKS, HEARTBEAT_TICKS, this::tick));
        if (prev != null) prev.close();
    }

    public void setActionBar(UUID playerId, Key sourceKey, int priority, Component message, long ttlMillis) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(sourceKey, "sourceKey");
        Objects.requireNonNull(message, "message");
        HudPlayerState state = players.computeIfAbsent(playerId, ignored -> new HudPlayerState());
        state.setActionBar(sourceKey, priority, message, nanoClock.getAsLong(), ttlMillis);
        state.dispatchPending(sink, playerId);
    }

    public void clearActionBar(UUID playerId, Key sourceKey) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(sourceKey, "sourceKey");
        HudPlayerState state = players.get(playerId);
        if (state == null) return;
        state.clearActionBar(sourceKey, nanoClock.getAsLong());
        state.dispatchPending(sink, playerId);
        pruneIfEmpty(playerId, state);
    }

    public void setBossBar(UUID playerId, Key barKey, BossBarSpec spec) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(barKey, "barKey");
        Objects.requireNonNull(spec, "spec");
        HudPlayerState state = players.computeIfAbsent(playerId, ignored -> new HudPlayerState());
        state.setBossBar(barKey, spec, nanoClock.getAsLong(), maxVisibleBossBars);
        state.dispatchPending(sink, playerId);
    }

    public void clearBossBar(UUID playerId, Key barKey) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(barKey, "barKey");
        HudPlayerState state = players.get(playerId);
        if (state == null) return;
        state.clearBossBar(barKey, nanoClock.getAsLong(), maxVisibleBossBars);
        state.dispatchPending(sink, playerId);
        pruneIfEmpty(playerId, state);
    }

    public void tick() {
        if (players.isEmpty()) return;
        long now = nanoClock.getAsLong();
        for (var entry : players.entrySet()) {
            UUID playerId = entry.getKey();
            if (!sink.isPlayerOnline(playerId)) {
                onPlayerQuit(playerId);
                continue;
            }
            HudPlayerState state = entry.getValue();
            state.tick(now, maxVisibleBossBars);
            state.dispatchPending(sink, playerId);
            pruneIfEmpty(playerId, state);
        }
    }

    /** Registers Bukkit quit cleanup hooks for tracked players; close handle to unregister. */
    public Registration registerEvents(Plugin owner) {
        Objects.requireNonNull(owner, "owner");
        owner.getServer().getPluginManager().registerEvents(lifecycleListener, owner);
        return () -> HandlerList.unregisterAll(lifecycleListener);
    }

    public void onPlayerQuit(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        HudPlayerState removed = players.remove(playerId);
        if (removed == null) return;
        removed.clearAllAndQueueHides();
        removed.dispatchPending(sink, playerId);
    }

    public int trackedPlayerCount() { return players.size(); }

    @Override
    public void close() {
        Registration reg = ticker.getAndSet(null);
        if (reg != null) reg.close();
        HandlerList.unregisterAll(lifecycleListener);
        for (UUID playerId : List.copyOf(players.keySet())) onPlayerQuit(playerId);
    }

    private final class LifecycleListener implements Listener {
        @EventHandler
        public void onPlayerQuitEvent(PlayerQuitEvent event) { onPlayerQuit(event.getPlayer().getUniqueId()); }
    }

    private void pruneIfEmpty(UUID playerId, HudPlayerState state) {
        if (state.isEmpty()) players.remove(playerId, state);
    }

    private enum LiveHudSink implements HudPlayerState.HudSink {
        INSTANCE;

        @Override public boolean isPlayerOnline(UUID playerId) {
            return Bukkit.getServer() == null || Bukkit.getPlayer(playerId) != null;
        }

        @Override public void sendActionBar(UUID playerId, Component message) {
            Player player = Bukkit.getServer() == null ? null : Bukkit.getPlayer(playerId);
            if (player != null) player.sendActionBar(message);
        }

        @Override public void showBossBar(UUID playerId, BossBar bar) {
            Player player = Bukkit.getServer() == null ? null : Bukkit.getPlayer(playerId);
            if (player != null) player.showBossBar(bar);
        }

        @Override public void hideBossBar(UUID playerId, BossBar bar) {
            Player player = Bukkit.getServer() == null ? null : Bukkit.getPlayer(playerId);
            if (player != null) player.hideBossBar(bar);
        }
    }
}
