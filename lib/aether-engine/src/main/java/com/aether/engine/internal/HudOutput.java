package com.aether.engine.internal;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

/** Shard-owned output bound once to a single PLAY connection. */
public interface HudOutput {
    /** Resolves the current connection when the first layer is published. */
    @FunctionalInterface
    interface Factory {
        @Nullable HudOutput bind(SessionInternalAccess.PlaySession session);
    }

    void actionBar(Component message);

    Bar show(BossBar model);

    /** A visible client bar. Each operation emits only the corresponding change. */
    interface Bar {
        void title(Component title);
        void progress(float progress);
        void style(BossBar.Color color, BossBar.Overlay overlay);
        void remove();
    }
}
