package com.aether.sky.app.player;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class SkyPlayerDataTest {
    @Test void cleanupIsScopedAndPreservesProgressAndLocale() {
        var prefs = new SkyPlayerData.Preferences("en_us", "menu", "green", true);
        var progress = new SkyPlayerData.Progress(100, 200, 1, "classic=2;");
        var before = new SkyPlayerData("before", prefs, progress, "notice", false, "");
        var joined = before.removed("island-a", true).entered("after");
        assertEquals("after", joined.name());
        assertEquals(2, joined.progress().used("classic"));
        assertEquals("en_us", joined.prefs().language());
        assertFalse(joined.prefs().flight());
        assertTrue(joined.pending().isEmpty());
        assertSame(joined, joined.arrived("island-b"));
        assertTrue(joined.arrived("island-a").evict().isEmpty());
        assertTrue(before.removed("island-a", false).entered("after").prefs().flight());
    }
}
