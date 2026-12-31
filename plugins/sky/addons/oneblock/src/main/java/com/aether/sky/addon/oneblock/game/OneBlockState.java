package com.aether.sky.addon.oneblock.game;

import com.aether.core.io.NamedLongState.Layout;
import com.aether.core.io.NamedLongState;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Stat;

import java.util.Locale;

/** Stable qualified names on disk. Positive slots refer to the account, complemented slots to the run. */
public final class OneBlockState {
    private static final int MAGIC = 0x4f423401;
    private static final int FIRST_RUN = Stat.CYCLE.ordinal();
    private static final Layout PLAYER = layout(false).seal();
    private static final Layout RUN = layout(true).seal();

    private OneBlockState() {}

    public static int code(Stat key) {
        int index = key.ordinal();
        return index < FIRST_RUN ? index : ~(index - FIRST_RUN);
    }

    public static Layout layout(boolean temporary) {
        var layout = new Layout();
        for (var stat : Stat.values()) {
            if ((stat.ordinal() >= FIRST_RUN) == temporary) layout.register("base." + stat.name().toLowerCase(Locale.ROOT));
        }
        return layout;
    }

    static NamedLongState create(boolean temporary) {
        return new NamedLongState(MAGIC, temporary ? RUN : PLAYER);
    }
}
