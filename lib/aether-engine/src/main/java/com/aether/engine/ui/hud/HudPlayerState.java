package com.aether.engine.ui.hud;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.bossbar.BossBar.Color;
import net.kyori.adventure.bossbar.BossBar.Overlay;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Package-private per-player HUD arbitration state computing lock-free-dispatchable diffs
 * so Adventure packet writes never occur inside synchronized blocks ({@code CONC-04}).
 */
final class HudPlayerState {

    private static final long ACTION_BAR_REFRESH_NANOS = 1_000_000_000L;
    private static final Comparator<BossLayer> BOSS_ORDER = Comparator
            .comparingInt((BossLayer b) -> b.spec.priority()).reversed()
            .thenComparing(Comparator.comparingLong((BossLayer b) -> b.seq).reversed());

    interface HudSink {
        default boolean isPlayerOnline(UUID playerId) { return true; }
        void sendActionBar(UUID playerId, Component message);
        void showBossBar(UUID playerId, BossBar bar);
        void hideBossBar(UUID playerId, BossBar bar);
    }

    record BossUpdate(BossBar bar, boolean newlyShown, @Nullable Component title, float progress,
                      boolean progressChanged, @Nullable Color color, @Nullable Overlay overlay) {}

    record HudDiff(@Nullable Component actionBar, List<BossBar> barsToHide, List<BossUpdate> barsToApply) {
        static final HudDiff EMPTY = new HudDiff(null, List.of(), List.of());
        boolean isEmpty() { return actionBar == null && barsToHide.isEmpty() && barsToApply.isEmpty(); }
    }

    private record ActionLayer(Key key, int priority, Component message, boolean persistent, long expiresAtNanos, long seq) {
        boolean isExpired(long now) { return !persistent && (now - expiresAtNanos) >= 0L; }
    }

    private static final class BossLayer {
        final Key key;
        HudArbitrator.BossBarSpec spec;
        boolean persistent, visible;
        long expiresAtNanos, seq;
        @Nullable BossBar liveBar;
        @Nullable Component appliedTitle;
        float appliedProgress = Float.NaN;
        @Nullable Color appliedColor;
        @Nullable Overlay appliedOverlay;

        BossLayer(Key key, HudArbitrator.BossBarSpec spec, boolean persistent, long expiresAtNanos, long seq) {
            this.key = key;
            this.spec = spec;
            this.persistent = persistent;
            this.expiresAtNanos = expiresAtNanos;
            this.seq = seq;
        }

        boolean isExpired(long now) { return !persistent && (now - expiresAtNanos) >= 0L; }
    }

    final UUID playerId;
    private final Map<Key, ActionLayer> actionLayers = new LinkedHashMap<>();
    private final Map<Key, BossLayer> bossLayers = new LinkedHashMap<>();
    private final ArrayDeque<HudDiff> pendingDiffs = new ArrayDeque<>(4);
    private final AtomicBoolean draining = new AtomicBoolean();
    private @Nullable Key activeActionKey;
    private @Nullable Component activeActionMessage;
    private long lastActionSentNanos;
    private long sequence;

    HudPlayerState(UUID playerId) {
        this.playerId = playerId;
    }

    synchronized void setActionBar(Key key, int priority, Component message, long now, long ttlMillis) {
        boolean persistent = ttlMillis <= 0L;
        long expiry = persistent ? 0L : now + ttlMillis * 1_000_000L;
        actionLayers.put(key, new ActionLayer(key, priority, message, persistent, expiry, ++sequence));
        enqueueAction(computeActionBar(now));
    }

    synchronized void clearActionBar(Key key, long now) {
        if (actionLayers.remove(key) != null) enqueueAction(computeActionBar(now));
    }

    synchronized void setBossBar(Key key, HudArbitrator.BossBarSpec spec, long now, int maxVisible) {
        boolean persistent = spec.ttlMillis() <= 0L;
        long expiry = persistent ? 0L : now + spec.ttlMillis() * 1_000_000L;
        long seq = ++sequence;
        BossLayer layer = bossLayers.get(key);
        if (layer == null) {
            bossLayers.put(key, new BossLayer(key, spec, persistent, expiry, seq));
        } else {
            layer.spec = spec;
            layer.persistent = persistent;
            layer.expiresAtNanos = expiry;
            layer.seq = seq;
        }
        enqueueDiff(reconcileBossBars(now, maxVisible, null));
    }

    synchronized void clearBossBar(Key key, long now, int maxVisible) {
        BossLayer removed = bossLayers.remove(key);
        if (removed == null) return;
        List<BossBar> toHide = (removed.visible && removed.liveBar != null) ? new ArrayList<>(List.of(removed.liveBar)) : null;
        enqueueDiff(reconcileBossBars(now, maxVisible, toHide));
    }

    synchronized void tick(long now, int maxVisible) {
        Component action = computeActionBar(now);
        List<BossBar> expiredHides = evictExpiredBossBars(now);
        if (expiredHides.isEmpty()) {
            enqueueAction(action);
            return;
        }
        HudDiff bossDiff = reconcileBossBars(now, maxVisible, expiredHides);
        enqueueDiff(new HudDiff(action, bossDiff.barsToHide(), bossDiff.barsToApply()));
    }

    synchronized void clearAllAndQueueHides() {
        List<BossBar> toHide = null;
        for (BossLayer layer : bossLayers.values()) {
            if (layer.visible && layer.liveBar != null) {
                if (toHide == null) toHide = new ArrayList<>(bossLayers.size());
                toHide.add(layer.liveBar);
            }
        }
        bossLayers.clear();
        actionLayers.clear();
        pendingDiffs.clear();
        activeActionKey = null;
        activeActionMessage = null;
        if (toHide != null) pendingDiffs.addLast(new HudDiff(null, toHide, List.of()));
    }

    synchronized boolean isEmpty() { return actionLayers.isEmpty() && bossLayers.isEmpty() && pendingDiffs.isEmpty(); }

    /** Lock-free serialized FIFO trampoline draining queued diffs in exact commit order outside monitor ({@code CONC-04}). */
    void dispatchPending(HudSink sink, UUID playerId) {
        if (!draining.compareAndSet(false, true)) return;
        try {
            for (;;) {
                HudDiff next = pollPending();
                if (next != null) {
                    applyDiff(sink, playerId, next);
                    continue;
                }
                draining.set(false);
                if (!hasPending() || !draining.compareAndSet(false, true)) return;
            }
        } catch (Throwable t) {
            draining.set(false);
            throw t;
        }
    }

    private synchronized @Nullable HudDiff pollPending() { return pendingDiffs.pollFirst(); }
    private synchronized boolean hasPending() { return !pendingDiffs.isEmpty(); }
    private void enqueueAction(@Nullable Component action) { if (action != null) pendingDiffs.addLast(new HudDiff(action, List.of(), List.of())); }
    private void enqueueDiff(HudDiff diff) { if (!diff.isEmpty()) pendingDiffs.addLast(diff); }

    private static void applyDiff(HudSink sink, UUID playerId, HudDiff diff) {
        List<BossBar> hides = diff.barsToHide();
        for (int i = 0, n = hides.size(); i < n; i++) sink.hideBossBar(playerId, hides.get(i));
        List<BossUpdate> updates = diff.barsToApply();
        for (int i = 0, n = updates.size(); i < n; i++) applyBossUpdate(sink, playerId, updates.get(i));
        if (diff.actionBar() != null) sink.sendActionBar(playerId, diff.actionBar());
    }

    private static void applyBossUpdate(HudSink sink, UUID playerId, BossUpdate u) {
        if (u.title() != null) u.bar().name(u.title());
        if (u.progressChanged()) u.bar().progress(u.progress());
        if (u.color() != null) u.bar().color(u.color());
        if (u.overlay() != null) u.bar().overlay(u.overlay());
        if (u.newlyShown()) sink.showBossBar(playerId, u.bar());
    }

    private @Nullable Component computeActionBar(long now) {
        if (!actionLayers.isEmpty()) {
            Iterator<ActionLayer> it = actionLayers.values().iterator();
            while (it.hasNext()) { if (it.next().isExpired(now)) it.remove(); }
        }
        ActionLayer winner = pickActionWinner();
        if (winner == null) {
            if (activeActionKey == null) return null;
            activeActionKey = null;
            activeActionMessage = null;
            return Component.empty();
        }
        boolean changed = !winner.key.equals(activeActionKey) || !winner.message.equals(activeActionMessage);
        if (changed || (now - lastActionSentNanos) >= ACTION_BAR_REFRESH_NANOS) {
            activeActionKey = winner.key;
            activeActionMessage = winner.message;
            lastActionSentNanos = now;
            return winner.message;
        }
        return null;
    }

    private @Nullable ActionLayer pickActionWinner() {
        ActionLayer best = null;
        for (ActionLayer layer : actionLayers.values()) {
            if (best == null || layer.priority > best.priority
                    || (layer.priority == best.priority && layer.seq > best.seq)) {
                best = layer;
            }
        }
        return best;
    }

    private List<BossBar> evictExpiredBossBars(long now) {
        if (bossLayers.isEmpty()) return List.of();
        List<BossBar> toHide = null;
        var it = bossLayers.values().iterator();
        while (it.hasNext()) {
            BossLayer layer = it.next();
            if (layer.isExpired(now)) {
                if (layer.visible && layer.liveBar != null) {
                    if (toHide == null) toHide = new ArrayList<>(2);
                    toHide.add(layer.liveBar);
                }
                it.remove();
            }
        }
        return toHide == null ? List.of() : toHide;
    }

    private HudDiff reconcileBossBars(long now, int maxVisible, @Nullable List<BossBar> initialHides) {
        List<BossBar> hides = mergeHides(initialHides, evictExpiredBossBars(now));
        List<BossLayer> ranked = new ArrayList<>(bossLayers.values());
        ranked.sort(BOSS_ORDER);
        List<BossUpdate> updates = null;
        for (int i = 0, n = ranked.size(); i < n; i++) {
            BossLayer layer = ranked.get(i);
            if (i < maxVisible) {
                updates = appendVisibleUpdate(updates, prepareVisible(layer), Math.min(maxVisible, n));
            } else if (layer.visible && layer.liveBar != null) {
                layer.visible = false;
                hides = appendHide(hides, layer.liveBar);
            }
        }
        if (hides == null && updates == null) return HudDiff.EMPTY;
        return new HudDiff(null, hides == null ? List.of() : hides, updates == null ? List.of() : updates);
    }

    private static @Nullable List<BossBar> mergeHides(@Nullable List<BossBar> base, List<BossBar> extra) {
        if (extra.isEmpty()) return base;
        List<BossBar> out = base != null ? base : new ArrayList<>(extra.size());
        out.addAll(extra);
        return out;
    }

    private static List<BossBar> appendHide(@Nullable List<BossBar> hides, BossBar bar) {
        List<BossBar> out = hides != null ? hides : new ArrayList<>(2);
        out.add(bar);
        return out;
    }

    private static @Nullable List<BossUpdate> appendVisibleUpdate(@Nullable List<BossUpdate> updates, @Nullable BossUpdate u, int cap) {
        if (u == null) return updates;
        List<BossUpdate> out = updates != null ? updates : new ArrayList<>(cap);
        out.add(u);
        return out;
    }

    private @Nullable BossUpdate prepareVisible(BossLayer layer) {
        HudArbitrator.BossBarSpec s = layer.spec;
        boolean newlyShown = !layer.visible;
        if (layer.liveBar == null) {
            layer.liveBar = BossBar.bossBar(s.title(), s.progress(), s.color(), s.overlay());
            recordApplied(layer, s);
            return new BossUpdate(layer.liveBar, true, null, s.progress(), false, null, null);
        }
        Component newTitle = s.title().equals(layer.appliedTitle) ? null : s.title();
        boolean progChanged = Float.compare(s.progress(), layer.appliedProgress) != 0;
        Color newColor = s.color() == layer.appliedColor ? null : s.color();
        Overlay newOverlay = s.overlay() == layer.appliedOverlay ? null : s.overlay();
        recordApplied(layer, s);
        if (!newlyShown && newTitle == null && !progChanged && newColor == null && newOverlay == null) return null;
        return new BossUpdate(layer.liveBar, newlyShown, newTitle, s.progress(), progChanged, newColor, newOverlay);
    }

    private static void recordApplied(BossLayer layer, HudArbitrator.BossBarSpec s) {
        layer.visible = true;
        layer.appliedTitle = s.title();
        layer.appliedProgress = s.progress();
        layer.appliedColor = s.color();
        layer.appliedOverlay = s.overlay();
    }
}
