package com.aether.engine.ui.hud;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.bossbar.BossBar.Color;
import net.kyori.adventure.bossbar.BossBar.Overlay;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
        void sendActionBar(UUID playerId, Component message);
        void showBossBar(UUID playerId, BossBar bar);
        void hideBossBar(UUID playerId, BossBar bar);
    }

    record BossUpdate(
            BossBar bar,
            boolean newlyShown,
            @Nullable Component title,
            float progress,
            boolean progressChanged,
            @Nullable Color color,
            @Nullable Overlay overlay
    ) {}

    record HudDiff(
            @Nullable Component actionBar,
            List<BossBar> barsToHide,
            List<BossUpdate> barsToApply
    ) {
        static final HudDiff EMPTY = new HudDiff(null, List.of(), List.of());
    }

    private record ActionLayer(
            Key key, int priority, Component message, boolean persistent, long expiresAtNanos, long seq
    ) {
        boolean isExpired(long now) {
            return !persistent && (now - expiresAtNanos) >= 0L;
        }
    }

    private static final class BossLayer {
        final Key key;
        HudArbitrator.BossBarSpec spec;
        boolean persistent;
        long expiresAtNanos;
        long seq;
        @Nullable BossBar liveBar;
        boolean visible;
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

        boolean isExpired(long now) {
            return !persistent && (now - expiresAtNanos) >= 0L;
        }
    }

    private final Map<Key, ActionLayer> actionLayers = new LinkedHashMap<>();
    private final Map<Key, BossLayer> bossLayers = new LinkedHashMap<>();
    private @Nullable Key activeActionKey;
    private @Nullable Component activeActionMessage;
    private long lastActionSentNanos;
    private long sequence;

    synchronized HudDiff setActionBar(Key key, int priority, Component message, long now, long ttlMillis) {
        boolean persistent = ttlMillis <= 0L;
        long expiry = persistent ? 0L : now + ttlMillis * 1_000_000L;
        actionLayers.put(key, new ActionLayer(key, priority, message, persistent, expiry, ++sequence));
        return new HudDiff(computeActionBar(now), List.of(), List.of());
    }

    synchronized HudDiff clearActionBar(Key key, long now) {
        if (actionLayers.remove(key) == null) return HudDiff.EMPTY;
        return new HudDiff(computeActionBar(now), List.of(), List.of());
    }

    synchronized HudDiff setBossBar(Key key, HudArbitrator.BossBarSpec spec, long now, int maxVisible) {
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
        return reconcileBossBars(now, maxVisible, null);
    }

    synchronized HudDiff clearBossBar(Key key, long now, int maxVisible) {
        BossLayer removed = bossLayers.remove(key);
        if (removed == null) return HudDiff.EMPTY;
        List<BossBar> toHide = (removed.visible && removed.liveBar != null)
                ? new ArrayList<>(List.of(removed.liveBar))
                : new ArrayList<>(0);
        return reconcileBossBars(now, maxVisible, toHide);
    }

    synchronized HudDiff tick(long now, int maxVisible) {
        Component action = computeActionBar(now);
        List<BossBar> expiredHides = evictExpiredBossBars(now);
        if (expiredHides.isEmpty()) {
            return action == null ? HudDiff.EMPTY : new HudDiff(action, List.of(), List.of());
        }
        HudDiff bossDiff = reconcileBossBars(now, maxVisible, expiredHides);
        return new HudDiff(action, bossDiff.barsToHide(), bossDiff.barsToApply());
    }

    synchronized List<BossBar> clearAll() {
        List<BossBar> toHide = new ArrayList<>();
        for (BossLayer layer : bossLayers.values()) {
            if (layer.visible && layer.liveBar != null) toHide.add(layer.liveBar);
        }
        bossLayers.clear();
        actionLayers.clear();
        activeActionKey = null;
        activeActionMessage = null;
        return toHide;
    }

    synchronized boolean isEmpty() {
        return actionLayers.isEmpty() && bossLayers.isEmpty();
    }

    static void applyDiff(HudSink sink, UUID playerId, HudDiff diff) {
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
        actionLayers.values().removeIf(layer -> layer.isExpired(now));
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
        List<BossBar> toHide = new ArrayList<>(0);
        var it = bossLayers.values().iterator();
        while (it.hasNext()) {
            BossLayer layer = it.next();
            if (layer.isExpired(now)) {
                if (layer.visible && layer.liveBar != null) toHide.add(layer.liveBar);
                it.remove();
            }
        }
        return toHide;
    }

    private HudDiff reconcileBossBars(long now, int maxVisible, @Nullable List<BossBar> initialHides) {
        List<BossBar> hides = initialHides != null ? initialHides : new ArrayList<>(0);
        hides.addAll(evictExpiredBossBars(now));
        List<BossLayer> ranked = new ArrayList<>(bossLayers.values());
        ranked.sort(BOSS_ORDER);
        List<BossUpdate> updates = new ArrayList<>(Math.min(maxVisible, ranked.size()));
        for (int i = 0, n = ranked.size(); i < n; i++) {
            BossLayer layer = ranked.get(i);
            if (i < maxVisible) {
                BossUpdate update = prepareVisible(layer);
                if (update != null) updates.add(update);
            } else if (layer.visible && layer.liveBar != null) {
                layer.visible = false;
                hides.add(layer.liveBar);
            }
        }
        return new HudDiff(null, hides, updates);
    }

    private @Nullable BossUpdate prepareVisible(BossLayer layer) {
        HudArbitrator.BossBarSpec s = layer.spec;
        boolean newlyShown = !layer.visible;
        if (layer.liveBar == null) {
            layer.liveBar = BossBar.bossBar(s.title(), s.progress(), s.color(), s.overlay());
            layer.visible = true;
            layer.appliedTitle = s.title();
            layer.appliedProgress = s.progress();
            layer.appliedColor = s.color();
            layer.appliedOverlay = s.overlay();
            return new BossUpdate(layer.liveBar, true, null, s.progress(), false, null, null);
        }
        Component newTitle = s.title().equals(layer.appliedTitle) ? null : s.title();
        boolean progChanged = Float.compare(s.progress(), layer.appliedProgress) != 0;
        Color newColor = s.color() == layer.appliedColor ? null : s.color();
        Overlay newOverlay = s.overlay() == layer.appliedOverlay ? null : s.overlay();
        layer.visible = true;
        layer.appliedTitle = s.title();
        layer.appliedProgress = s.progress();
        layer.appliedColor = s.color();
        layer.appliedOverlay = s.overlay();
        if (!newlyShown && newTitle == null && !progChanged && newColor == null && newOverlay == null) return null;
        return new BossUpdate(layer.liveBar, newlyShown, newTitle, s.progress(), progChanged, newColor, newOverlay);
    }
}
