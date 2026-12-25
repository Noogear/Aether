package com.aether.engine.ui.hud;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.runtime.AetherScheduler;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Multi-plugin per-player HUD arbitrator managing prioritized ActionBar layers and
 * dirty-coalesced Adventure {@link BossBar} slots stored directly inside {@link SessionRegistry}.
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

    private final SessionRegistry sessions;
    private final SessionKey<HudPlayerState> hudKey;
    private final int maxVisibleBossBars;
    private final LongSupplier nanoClock;
    private final HudPlayerState.HudSink sink;
    private final AtomicReference<@Nullable Registration> ticker = new AtomicReference<>();

    public HudArbitrator(int maxVisibleBossBars) { this(SessionRegistry.forStandalone(), maxVisibleBossBars); }
    public HudArbitrator(SessionRegistry sessions) { this(sessions, DEFAULT_MAX_VISIBLE_BOSSBARS); }

    public HudArbitrator(SessionRegistry sessions, int maxVisibleBossBars) {
        this(sessions, maxVisibleBossBars, System::nanoTime, LiveHudSink.INSTANCE);
    }

    HudArbitrator(int maxVisibleBossBars, LongSupplier nanoClock, HudPlayerState.HudSink sink) {
        this(SessionRegistry.forStandalone(), maxVisibleBossBars, nanoClock, sink);
    }

    private HudArbitrator(
            SessionRegistry sessions, int maxVisibleBossBars, LongSupplier nanoClock, HudPlayerState.HudSink sink
    ) {
        if (maxVisibleBossBars < 1) throw new IllegalArgumentException("maxVisibleBossBars must be >= 1: " + maxVisibleBossBars);
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.maxVisibleBossBars = maxVisibleBossBars;
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.hudKey = sessions.keys().register("aether:hud_state", null, this::detachState, false);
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
        HudPlayerState state = getOrCreateState(playerId);
        if (state == null) return;
        state.setActionBar(sourceKey, priority, message, nanoClock.getAsLong(), ttlMillis);
        state.dispatchPending(sink, playerId);
    }

    public void clearActionBar(UUID playerId, Key sourceKey) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(sourceKey, "sourceKey");
        AetherSession session = sessions.find(playerId);
        HudPlayerState state = session != null ? session.get(hudKey) : null;
        if (state == null) return;
        state.clearActionBar(sourceKey, nanoClock.getAsLong());
        state.dispatchPending(sink, playerId);
        pruneIfEmpty(session, state);
    }

    public void setBossBar(UUID playerId, Key barKey, BossBarSpec spec) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(barKey, "barKey");
        Objects.requireNonNull(spec, "spec");
        HudPlayerState state = getOrCreateState(playerId);
        if (state == null) return;
        state.setBossBar(barKey, spec, nanoClock.getAsLong(), maxVisibleBossBars);
        state.dispatchPending(sink, playerId);
    }

    public void clearBossBar(UUID playerId, Key barKey) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(barKey, "barKey");
        AetherSession session = sessions.find(playerId);
        HudPlayerState state = session != null ? session.get(hudKey) : null;
        if (state == null) return;
        state.clearBossBar(barKey, nanoClock.getAsLong(), maxVisibleBossBars);
        state.dispatchPending(sink, playerId);
        pruneIfEmpty(session, state);
    }

    public void tick() {
        long now = nanoClock.getAsLong();
        for (AetherSession session : sessions.onlineSnapshot()) {
            HudPlayerState state = session.get(hudKey);
            if (state == null) continue;
            UUID playerId = state.playerId;
            if (!sink.isPlayerOnline(playerId)) {
                onPlayerQuit(playerId);
                continue;
            }
            state.tick(now, maxVisibleBossBars);
            state.dispatchPending(sink, playerId);
            pruneIfEmpty(session, state);
        }
    }

    public void onPlayerQuit(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        AetherSession session = sessions.find(playerId);
        if (session == null) return;
        HudPlayerState removed = session.remove(hudKey);
        if (removed != null) detachState(removed);
    }

    public int trackedPlayerCount() {
        int count = 0;
        for (AetherSession session : sessions.onlineSnapshot()) {
            if (session.get(hudKey) != null) count++;
        }
        return count;
    }

    @Override
    public void close() {
        Registration reg = ticker.getAndSet(null);
        if (reg != null) reg.close();
        for (AetherSession session : sessions.onlineSnapshot()) {
            HudPlayerState removed = session.remove(hudKey);
            if (removed != null) detachState(removed);
        }
        sessions.keys().unregister(hudKey);
    }

    private @Nullable HudPlayerState getOrCreateState(UUID playerId) {
        AetherSession session = sessions.findOrAttachSynthetic(playerId);
        if (session == null) return null;
        HudPlayerState existing = session.get(hudKey);
        if (existing != null) return existing;
        HudPlayerState created = new HudPlayerState(playerId);
        return session.update(hudKey, cur -> cur != null ? cur : created);
    }

    private void detachState(HudPlayerState state) {
        state.clearAllAndQueueHides();
        state.dispatchPending(sink, state.playerId);
    }

    private void pruneIfEmpty(AetherSession session, HudPlayerState expected) {
        if (expected.isEmpty()) {
            session.remove(hudKey, expected);
        }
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
