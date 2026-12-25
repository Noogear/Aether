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

    private record SessionHudEntry(UUID playerId, HudPlayerState state) {}

    private final SessionRegistry sessions;
    private final SessionKey<SessionHudEntry> hudKey;
    private final int maxVisibleBossBars;
    private final LongSupplier nanoClock;
    private final HudPlayerState.HudSink sink;
    private final AtomicReference<@Nullable Registration> ticker = new AtomicReference<>();

    public HudArbitrator() { this(SessionRegistry.forStandalone(), DEFAULT_MAX_VISIBLE_BOSSBARS); }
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
        this.hudKey = sessions.keys().register("aether:hud_state", null, this::detachEntry, false);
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
        SessionHudEntry entry = getOrCreateEntry(playerId);
        if (entry == null) return;
        entry.state().setActionBar(sourceKey, priority, message, nanoClock.getAsLong(), ttlMillis);
        entry.state().dispatchPending(sink, playerId);
    }

    public void clearActionBar(UUID playerId, Key sourceKey) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(sourceKey, "sourceKey");
        AetherSession session = sessions.find(playerId);
        SessionHudEntry entry = session != null ? session.get(hudKey) : null;
        if (entry == null) return;
        entry.state().clearActionBar(sourceKey, nanoClock.getAsLong());
        entry.state().dispatchPending(sink, playerId);
        pruneIfEmpty(session, entry);
    }

    public void setBossBar(UUID playerId, Key barKey, BossBarSpec spec) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(barKey, "barKey");
        Objects.requireNonNull(spec, "spec");
        SessionHudEntry entry = getOrCreateEntry(playerId);
        if (entry == null) return;
        entry.state().setBossBar(barKey, spec, nanoClock.getAsLong(), maxVisibleBossBars);
        entry.state().dispatchPending(sink, playerId);
    }

    public void clearBossBar(UUID playerId, Key barKey) {
        Objects.requireNonNull(playerId, "playerId");
        Objects.requireNonNull(barKey, "barKey");
        AetherSession session = sessions.find(playerId);
        SessionHudEntry entry = session != null ? session.get(hudKey) : null;
        if (entry == null) return;
        entry.state().clearBossBar(barKey, nanoClock.getAsLong(), maxVisibleBossBars);
        entry.state().dispatchPending(sink, playerId);
        pruneIfEmpty(session, entry);
    }

    public void tick() {
        long now = nanoClock.getAsLong();
        for (AetherSession session : sessions.onlineSnapshot()) {
            SessionHudEntry entry = session.get(hudKey);
            if (entry == null) continue;
            UUID playerId = entry.playerId();
            if (!sink.isPlayerOnline(playerId)) {
                onPlayerQuit(playerId);
                continue;
            }
            entry.state().tick(now, maxVisibleBossBars);
            entry.state().dispatchPending(sink, playerId);
            pruneIfEmpty(session, entry);
        }
    }

    public void onPlayerQuit(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        AetherSession session = sessions.find(playerId);
        if (session == null) return;
        SessionHudEntry removed = session.remove(hudKey);
        if (removed != null) detachEntry(removed);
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
            SessionHudEntry removed = session.remove(hudKey);
            if (removed != null) detachEntry(removed);
        }
        sessions.keys().unregister(hudKey);
    }

    private @Nullable SessionHudEntry getOrCreateEntry(UUID playerId) {
        AetherSession session = sessions.findOrAttachSynthetic(playerId);
        if (session == null) return null;
        SessionHudEntry existing = session.get(hudKey);
        if (existing != null) return existing;
        SessionHudEntry created = new SessionHudEntry(playerId, new HudPlayerState());
        return session.update(hudKey, cur -> cur != null ? cur : created);
    }

    private void detachEntry(SessionHudEntry entry) {
        entry.state().clearAllAndQueueHides();
        entry.state().dispatchPending(sink, entry.playerId());
    }

    private void pruneIfEmpty(AetherSession session, SessionHudEntry expected) {
        if (expected.state().isEmpty()) {
            session.update(hudKey, cur -> cur == expected ? null : cur);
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
