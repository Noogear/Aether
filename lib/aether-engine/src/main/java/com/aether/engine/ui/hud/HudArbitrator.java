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

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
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
            if (!Float.isFinite(progress) || progress < 0.0F || progress > 1.0F) {
                throw new IllegalArgumentException("BossBar progress must be in [0.0, 1.0]: " + progress);
            }
        }
    }

    private final Set<HudPlayerState> active = ConcurrentHashMap.newKeySet();
    private final SessionRegistry sessions;
    private final SessionKey<HudPlayerState> hudKey;
    private final int maxVisibleBossBars;
    private final LongSupplier nanoClock;
    private final HudPlayerState.HudSink sink;
    private final AtomicReference<@Nullable Registration> ticker = new AtomicReference<>();

    /** Creates a standalone headless arbitrator backed by a no-op sink (for benchmarks/tests). */
    public HudArbitrator(int maxVisibleBossBars) {
        this(SessionRegistry.forStandalone(), maxVisibleBossBars, System::nanoTime, NoopHudSink.INSTANCE);
    }
    public HudArbitrator(SessionRegistry sessions) { this(sessions, DEFAULT_MAX_VISIBLE_BOSSBARS); }

    public HudArbitrator(SessionRegistry sessions, int maxVisibleBossBars) {
        this(sessions, maxVisibleBossBars, System::nanoTime, LiveHudSink.INSTANCE);
    }

    HudArbitrator(int maxVisibleBossBars, LongSupplier nanoClock, HudPlayerState.HudSink sink) {
        this(SessionRegistry.forStandalone(), maxVisibleBossBars, nanoClock, sink);
    }

    HudArbitrator(
            SessionRegistry sessions, int maxVisibleBossBars, LongSupplier nanoClock, HudPlayerState.HudSink sink
    ) {
        if (maxVisibleBossBars < 1) throw new IllegalArgumentException("maxVisibleBossBars must be >= 1: " + maxVisibleBossBars);
        this.sessions = Objects.requireNonNull(sessions, "sessions");
        this.maxVisibleBossBars = maxVisibleBossBars;
        this.nanoClock = nanoClock;
        this.sink = sink;
        this.hudKey = sessions.keys().register("aether:hud_state", HudPlayerState::new, this::detachState, false);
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
        publish(playerId, state -> state.setActionBar(sourceKey, priority, message, nanoClock.getAsLong(), ttlMillis));
    }

    /** Frames for 1, 2, ... seconds remaining, evaluated by the shared heartbeat against a nanoTime deadline. */
    public void setCountdown(UUID playerId, Key sourceKey, int priority, List<? extends Component> frames, long deadlineNanos) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(sourceKey, "sourceKey");
        List<Component> seconds = List.copyOf(frames);
        if (seconds.isEmpty()) throw new IllegalArgumentException("Countdown needs at least one frame");
        publish(playerId, state -> state.setCountdown(sourceKey, priority, seconds, nanoClock.getAsLong(), deadlineNanos));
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
        publish(playerId, state -> state.setBossBar(barKey, spec, nanoClock.getAsLong(), maxVisibleBossBars));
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
        for (HudPlayerState state : active) {
            AetherSession session = state.session;
            if (session.get(hudKey) != state) continue;
            UUID playerId = session.playerId();
            if (!sink.isPlayerOnline(playerId)) {
                if (session.remove(hudKey, state)) detachState(state);
                continue;
            }
            if (!state.tick(now, maxVisibleBossBars)) continue;
            state.dispatchPending(sink, playerId);
            pruneIfEmpty(session, state);
        }
    }

    public void onPlayerQuit(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        AetherSession session = sessions.find(playerId);
        if (session != null) detachFromSession(session);
    }

    public int trackedPlayerCount() {
        return active.size();
    }

    @Override
    public void close() {
        Registration reg = ticker.getAndSet(null);
        if (reg != null) reg.close();
        for (HudPlayerState state : active) {
            if (state.session.remove(hudKey, state)) detachState(state);
        }
        sessions.keys().unregister(hudKey);
    }

    private void detachFromSession(AetherSession session) {
        HudPlayerState removed = session.remove(hudKey);
        if (removed != null) detachState(removed);
    }

    private void publish(UUID playerId, Consumer<HudPlayerState> update) {
        AetherSession session = sessions.findOrAttachSynthetic(playerId);
        if (session == null) return;
        while (sessions.find(playerId) == session) {
            var state = session.getOrCreate(hudKey);
            synchronized (state) {
                if (session.get(hudKey) != state) continue;
                update.accept(state);
                active.add(state);
            }
            state.dispatchPending(sink, playerId);
            return;
        }
    }

    private void detachState(HudPlayerState state) {
        synchronized (state) {
            active.remove(state);
        }
        state.clearAllAndQueueHides();
        state.dispatchPending(sink, state.session.playerId());
    }

    private void pruneIfEmpty(AetherSession session, HudPlayerState expected) {
        synchronized (expected) {
            if (expected.isEmpty() && session.remove(hudKey, expected)) active.remove(expected);
        }
    }

    private enum NoopHudSink implements HudPlayerState.HudSink {
        INSTANCE;

        @Override public boolean isPlayerOnline(UUID playerId) { return true; }
        @Override public void sendActionBar(UUID playerId, Component message) {}
        @Override public void showBossBar(UUID playerId, BossBar bar) {}
        @Override public void hideBossBar(UUID playerId, BossBar bar) {}
    }

    private enum LiveHudSink implements HudPlayerState.HudSink {
        INSTANCE;

        @Override public boolean isPlayerOnline(UUID playerId) {
            return Bukkit.getPlayer(playerId) != null;
        }

        @Override public void sendActionBar(UUID playerId, Component message) {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null) player.sendActionBar(message);
        }

        @Override public void showBossBar(UUID playerId, BossBar bar) {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null) player.showBossBar(bar);
        }

        @Override public void hideBossBar(UUID playerId, BossBar bar) {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null) player.hideBossBar(bar);
        }
    }
}
