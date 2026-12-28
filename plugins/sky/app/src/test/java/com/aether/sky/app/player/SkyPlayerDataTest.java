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
import java.util.Map;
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
            var codec = new SkyPlayers.Codec(schema, () -> "blue");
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
            assertNull(db.read(s -> SkyPlayers.resolveOffline(s, schema, "First")));
            assertEquals(id, db.read(s -> SkyPlayers.resolveOffline(s, schema, "sEcOnD")));
            UUID other = UUID.randomUUID();
            codec.saveBatch(List.of(new DirtyEntry<>(other, codec.createDefault(other, "second"))));
            assertThrows(com.aether.sky.api.SkyProblem.class, () -> db.read(s -> SkyPlayers.resolveOffline(s, schema, "Second")));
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

    @Test void mapNamesOnlyLoadCurrentModeActiveIslandOwners(@TempDir Path dir) {
        try (var io = new BackgroundIoExecutor("sky-player-map", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("player.db"), "players"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var codec = new SkyPlayers.Codec(schema, () -> "blue");
            var active = UUID.randomUUID();
            var deleted = UUID.randomUUID();
            var other = UUID.randomUUID();
            codec.saveBatch(List.of(
                    new DirtyEntry<>(active, codec.createDefault(active, "Alpha")),
                    new DirtyEntry<>(deleted, codec.createDefault(deleted, "Beta")),
                    new DirtyEntry<>(other, codec.createDefault(other, "Gamma"))));
            db.writeTransactionVoid(s -> {
                var sql = "INSERT INTO " + schema.islands
                        + "(id,owner_uuid,name,game_mode,grid_x,grid_z,spiral_index,size_chunks,status,version,blueprint,created_at,last_active_at,max_size_chunks)"
                        + " VALUES(?,?,'',?,?,0,?,3,?,1,'classic',0,0,3)";
                s.update(sql, p -> p.setString(1, "a").setString(2, active.toString()).setString(3, "sky")
                        .setInt(4, 1).setInt(5, 1).setString(6, "ACTIVE"));
                s.update(sql, p -> p.setString(1, "b").setString(2, deleted.toString()).setString(3, "sky")
                        .setInt(4, 2).setInt(5, 2).setString(6, "SOFT_DELETED"));
                s.update(sql, p -> p.setString(1, "c").setString(2, other.toString()).setString(3, "elsewhere")
                        .setInt(4, 3).setInt(5, 3).setString(6, "ACTIVE"));
            });
            assertEquals(Map.of(active, "Alpha"), SkyPlayers.islandOwnerNames(schema, "sky").join());
            assertEquals(Map.of(other, "Gamma"), SkyPlayers.islandOwnerNames(schema, "elsewhere").join());
        }
    }
}
