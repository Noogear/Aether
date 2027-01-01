package com.aether.engine.ui.hud;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;

/** One source needs no map. The insertion order of competing sources breaks priority ties. */
final class ActionBarLayers {
    private static final long SECOND = 1_000_000_000L;

    record Layer(Key key, int priority, Component message, @Nullable List<Component> frames, long expires) {}

    private @Nullable Layer single;
    private @Nullable LinkedHashMap<Key, Layer> competing;
    private @Nullable Layer winner;
    private @Nullable Component displayed;
    private long refresh;
    private long expiry = HudPlayerState.NEVER;
    private long next = HudPlayerState.NEVER;

    long next() { return next; }
    boolean empty() { return winner == null; }

    @Nullable Component set(Layer layer, long now) {
        put(layer);
        return select(now);
    }

    @Nullable Component setAll(List<Layer> layers, long now) {
        for (int i = 0, n = layers.size(); i < n; i++) put(layers.get(i));
        return select(now);
    }

    private void put(Layer layer) {
        Key key = layer.key;
        if (competing == null) {
            if (single == null || single.key.equals(key)) {
                single = layer;
                return;
            }
            competing = new LinkedHashMap<>();
            competing.put(single.key, single);
            single = null;
        }
        competing.putLast(key, layer);
    }

    @Nullable Component remove(Layer expected, long now) {
        Layer current = competing == null ? single : competing.get(expected.key);
        return current == expected ? remove(expected.key, now) : null;
    }

    @Nullable Component remove(Key key, long now) {
        if (competing != null) {
            if (competing.remove(key) == null) return null;
        } else {
            if (single == null || !single.key.equals(key)) return null;
            single = null;
        }
        return select(now);
    }

    @Nullable Component tick(long now) {
        if (!HudPlayerState.due(next, now)) return null;
        if (HudPlayerState.due(expiry, now)) return select(now);
        return render(winner, now, false);
    }

    private @Nullable Component select(long now) {
        Layer previous = winner;
        Layer best;
        if (competing == null) {
            best = single;
            if (best != null && HudPlayerState.due(best.expires, now)) single = best = null;
            expiry = best == null ? HudPlayerState.NEVER : best.expires;
        } else {
            best = selectCompeting(now);
        }
        winner = best;
        if (best == null) {
            next = HudPlayerState.NEVER;
            displayed = null;
            return previous == null ? null : Component.empty();
        }
        return render(best, now, previous == null || !previous.key.equals(best.key));
    }

    private @Nullable Layer selectCompeting(long now) {
        Layer best = null;
        expiry = HudPlayerState.NEVER;
        var it = competing.values().iterator();
        while (it.hasNext()) {
            var candidate = it.next();
            if (HudPlayerState.due(candidate.expires, now)) {
                it.remove();
                continue;
            }
            expiry = HudPlayerState.earlier(expiry, candidate.expires);
            if (best == null || candidate.priority >= best.priority) best = candidate;
        }
        if (competing.size() <= 1) {
            single = best;
            competing = null;
        }
        return best;
    }

    private @Nullable Component render(Layer current, long now, boolean changed) {
        Component message = current.message;
        next = expiry;
        if (current.frames != null) {
            int index = (int) Math.min((current.expires - now - 1) / SECOND, current.frames.size() - 1L);
            message = current.frames.get(index);
            next = HudPlayerState.earlier(next, current.expires - index * SECOND);
        }
        boolean send = changed || now - refresh >= 0 || !message.equals(displayed);
        if (send) {
            displayed = message;
            refresh = now + SECOND;
        }
        next = HudPlayerState.earlier(next, refresh);
        return send ? message : null;
    }
}
