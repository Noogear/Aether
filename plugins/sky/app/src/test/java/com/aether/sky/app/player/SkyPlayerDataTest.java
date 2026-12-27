package com.aether.sky.app.player;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.player.PlayerDataCodec.DirtyEntry;
import com.aether.sky.app.storage.SkySchema;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class SkyPlayerDataTest {
    @Test void playerReferencesRecognizeOnlyCanonicalUuids() {
        UUID id = UUID.randomUUID();
        assertEquals(id, SkyPlayers.parseId(id.toString().toUpperCase(java.util.Locale.ROOT)));
        assertNull(SkyPlayers.parseId("Player01"));
        assertNull(SkyPlayers.parseId("1-2-3-4-5"));
        assertNull(SkyPlayers.parseId("z" + id.toString().substring(1)));
    }

    @Test void cleanupIsScopedAndPreservesProgressAndPreferences() {
        var prefs = new SkyPlayerData.Preferences("menu", "green", true);
        var progress = new SkyPlayerData.Progress(100, 200, 1, "classic=2;");
        var before = new SkyPlayerData("before", prefs, progress, List.of(Component.text("notice")), false, "");
        var joined = before.removed("island-a", true).entered("after");
        assertEquals("after", joined.name());
        assertEquals(2, joined.progress().used("classic"));
        assertEquals("menu", joined.prefs().mode());
        assertFalse(joined.prefs().flight());
        assertTrue(joined.pending().isEmpty());
        assertSame(joined, joined.arrived("island-b"));
        assertTrue(joined.arrived("island-a").evict().isEmpty());
        assertTrue(before.removed("island-a", false).entered("after").prefs().flight());
    }

    @Test void freshSchemaRoundTripsEveryColumnAndDeferredMessages(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("sky-player-test", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("player.db"), "players"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var codec = new SkyPlayers.Codec(schema);
            UUID id = UUID.randomUUID();
            assertNull(codec.load(id));
            assertFalse(SkySchema.PLAYER_COLUMNS.contains("language"));
            var data = codec.createDefault(id, "First")
                    .preferences(new SkyPlayerData.Preferences("menu", "red", true))
                    .progress(new SkyPlayerData.Progress(11, 22, 3, "normal=2"))
                    .notify(Component.translatable("aether.sky.joined", Component.text("One\nTwo")))
                    .notify(Component.translatable("aether.sky.updated", Component.text("Island"), Component.translatable("aether.sky.actions.menu")))
                    .removed("gone", true);
            codec.saveBatch(List.of(new DirtyEntry<>(id, data)));
            assertEquals(data, codec.load(id));
            var joined = data.entered("Second");
            codec.saveBatch(List.of(new DirtyEntry<>(id, joined)));
            assertEquals(joined, codec.load(id));
        }
    }

    @Test void pendingNoticesAreCountCappedAtTwentyLines() {
        var data = new SkyPlayerData(
                "p", new SkyPlayerData.Preferences("smart", "blue", false),
                new SkyPlayerData.Progress(0, 0, 0, ""), List.of(), false, ""
        );
        for (int i = 1; i <= 25; i++) data = data.notify(Component.translatable("line-" + i));
        assertEquals(20, data.pending().size());
        assertEquals(Component.translatable("line-6"), data.pending().getFirst());
        assertEquals(Component.translatable("line-25"), data.pending().getLast());
    }
}
