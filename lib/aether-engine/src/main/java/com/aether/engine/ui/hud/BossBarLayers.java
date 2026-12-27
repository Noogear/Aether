package com.aether.engine.ui.hud;

import com.aether.engine.internal.HudOutput;
import com.aether.engine.ui.hud.HudArbitrator.BossBarSpec;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;

/** Keeps the small set of sources ranked. Replacing a source wins ties without re-sorting or copying. */
final class BossBarLayers {
    private static final class Layer {
        final Key key;
        BossBarSpec spec;
        long expires;
        HudOutput.@Nullable Bar visible;

        Layer(Key key, BossBarSpec spec) {
            this.key = key;
            this.spec = spec;
        }

        void hide() {
            if (visible == null) return;
            visible.remove();
            visible = null;
        }

        void show(HudOutput output) {
            if (visible == null) {
                visible = output.show(BossBar.bossBar(spec.title(), spec.progress(), spec.color(), spec.overlay()));
            }
        }

        void update(BossBarSpec previous) {
            if (visible == null) return;
            if (!spec.title().equals(previous.title())) visible.title(spec.title());
            if (spec.progress() != previous.progress()) visible.progress(spec.progress());
            if (spec.color() != previous.color() || spec.overlay() != previous.overlay()) {
                visible.style(spec.color(), spec.overlay());
            }
        }
    }

    private final ArrayList<Layer> layers;
    private final int limit;
    private final HudOutput output;
    private long next = HudPlayerState.NEVER;

    BossBarLayers(int limit, HudOutput output) {
        this.limit = limit;
        this.output = output;
        layers = new ArrayList<>(Math.min(4, limit));
    }

    boolean empty() { return layers.isEmpty(); }
    long next() { return next; }

    void set(Key key, BossBarSpec spec, long expires, long now) {
        int existing = indexOf(key);
        var layer = existing < 0 ? new Layer(key, spec) : layers.remove(existing);
        BossBarSpec previous = layer.spec;
        boolean wasVisible = layer.visible != null;
        layer.spec = spec;
        layer.expires = expires;
        int index = 0;
        while (index < layers.size() && layers.get(index).spec.priority() > spec.priority()) index++;
        layers.add(index, layer);
        reconcile(now);
        if (wasVisible) layer.update(previous);
    }

    private int indexOf(Key key) {
        for (int i = 0; i < layers.size(); i++) {
            if (layers.get(i).key.equals(key)) return i;
        }
        return -1;
    }

    void remove(Key key, long now) {
        int index = indexOf(key);
        if (index < 0) return;
        // Keep ownership of the client ID until the transport accepts REMOVE.
        layers.get(index).hide();
        layers.remove(index);
        reconcile(now);
    }

    void tick(long now) {
        if (HudPlayerState.due(next, now)) reconcile(now);
    }

    void clear() {
        RuntimeException failure = null;
        for (int i = 0; i < layers.size(); i++) {
            try {
                layers.get(i).hide();
            } catch (RuntimeException rejected) {
                if (failure == null) failure = rejected;
                else if (failure != rejected) failure.addSuppressed(rejected);
            }
        }
        layers.clear();
        if (failure != null) throw failure;
    }

    /** Hide outgoing bars before revealing replacements, including simultaneous expirations. */
    private void reconcile(long now) {
        next = HudPlayerState.NEVER;
        for (int i = layers.size() - 1; i >= 0; i--) {
            var layer = layers.get(i);
            if (HudPlayerState.due(layer.expires, now)) {
                layer.hide();
                layers.remove(i);
            } else {
                next = HudPlayerState.earlier(next, layer.expires);
            }
        }
        for (int i = limit; i < layers.size(); i++) layers.get(i).hide();
        for (int i = 0; i < Math.min(limit, layers.size()); i++) layers.get(i).show(output);
    }
}
