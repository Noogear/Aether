package com.aether.sky.app.storage;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.domain.TriStateBitSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SkyArchiveTest {
    @Test void restoringIslandDataPreservesCurrentRefundsAndPayouts(@TempDir Path folder) {
        try (var io = new BackgroundIoExecutor("sky-payments", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "archive"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            var archive = new SkyArchive(t, folder, io);
            String payouts = t.table("sky_warp_payouts");
            String target = db.writeTransaction(s -> {
                s.execute("CREATE TABLE " + payouts + "(tx VARCHAR(36) PRIMARY KEY)");
                s.execute("INSERT INTO " + t.system + " VALUES('mode','original')");
                s.execute("INSERT INTO " + t.pendingRefunds + "(tx_id,refund_id,actor_uuid,currency_code,"
                        + "attempts,created_at,stage) VALUES('old','r','a','coins',0,1,'OPEN')");
                return archive.capture(s, 2);
            });
            db.writeTransactionVoid(s -> {
                s.execute("UPDATE " + t.system + " SET meta_value='later'");
                s.execute("DELETE FROM " + t.pendingRefunds);
                s.execute("INSERT INTO " + payouts + " VALUES('unsettled')");
            });
            archive.requestRestoreAsync(target).join();
            db.writeTransactionVoid(s -> archive.restoreRequested(s));
            db.read(s -> {
                assertEquals("original", s.queryOne("SELECT meta_value FROM " + t.system + " WHERE meta_key='mode'",
                        SqlSession.ParamBinder.NONE, row -> row.getString(1)));
                assertNull(s.queryOne("SELECT tx_id FROM " + t.pendingRefunds, SqlSession.ParamBinder.NONE, row -> row.getString(1)));
                assertEquals("unsettled", s.queryOne("SELECT tx FROM " + payouts, SqlSession.ParamBinder.NONE, row -> row.getString(1)));
                return null;
            });
        }
    }

    @Test void restorePinsTargetAndSafetyUntilCommit(@TempDir Path folder) throws IOException {
        try (var io = new BackgroundIoExecutor("sky-test", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "archive"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            var archive = new SkyArchive(t, folder, io);
            var directory = folder.resolve("backups");
            var oldest = "sky-backup-20000101-000000-00000000.sky.gz";
            assertFalse(archive.due(0));
            var flush = new java.util.concurrent.CompletableFuture<Void>();
            var writing = archive.captureAsync(1, () -> flush);
            assertTrue(archive.busy());
            assertTrue(archive.captureAsync(1, () -> flush).isCompletedExceptionally());
            flush.complete(null);
            String saved = writing.join();
            assertFalse(archive.busy());
            assertFalse(archive.due(1));
            Files.move(directory.resolve(saved), directory.resolve(oldest));
            archive.requestRestoreAsync(oldest).join();
            db.writeTransactionVoid(s -> archive.capture(s, 1));
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> {
                archive.restoreRequested(s);
                throw new IllegalStateException("simulate a loader failure after restore");
            }));
            assertTrue(archive.list().contains(oldest));
            assertTrue(Files.exists(directory.resolve("restore.request")));
            String token = db.writeTransaction(archive::restoreRequested);
            assertEquals(token, db.writeTransaction(archive::restoreRequested));
            archive.completeRestore(token, 1);
            assertTrue(archive.list().contains(oldest));
            assertTrue(archive.list().contains(Files.readString(directory.resolve("before-restore.txt"))));
            assertFalse(Files.exists(directory.resolve("restore.request")));
            db.writeTransactionVoid(s -> archive.capture(s, 1));
            assertEquals(1, archive.list().size());
        }
    }

    @Test void oldestOfTenSurvivesRestartUntilRestoreAcknowledgement(@TempDir Path folder) throws IOException {
        try (var io = new BackgroundIoExecutor("archive-full", 1);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "archive"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var archive = new SkyArchive(schema, folder, io);
            for (int n = 0; n < 10; n++) db.writeTransactionVoid(s -> archive.capture(s, 10));
            String target = archive.listAsync().join().getLast();
            archive.requestRestoreAsync(target).join();
            String token = db.writeTransaction(archive::restoreRequested);
            var restarted = new SkyArchive(schema, folder, io);
            assertEquals(token, db.writeTransaction(restarted::restoreRequested));
            restarted.completeRestore(token, 10);
            assertEquals(10, restarted.list().size());
            assertTrue(restarted.list().contains(target));
            assertTrue(restarted.list().contains(Files.readString(folder.resolve("backups/before-restore.txt"))));
        }
    }

    @Test void restoresTemplatesAndExtensionsAndRollsBackCorruption(@TempDir Path folder) throws IOException {
        try (var io = new BackgroundIoExecutor("sky-test", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "archive"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            var template = new PermissionTemplate("Builder", 100, TriStateBitSet.EMPTY,
                    Map.of("sky_end", TriStateBitSet.EMPTY.with(42, TriStateBitSet.Value.DENY)));
            var templates = Map.of("builder", template, "member", template, "manager", template, "coop", template);
            String extra = t.extension("sky_test", java.util.List.of());
            var archive = new SkyArchive(t, folder, io);
            db.writeTransactionVoid(s -> {
                s.execute("INSERT INTO " + t.permissions + " VALUES('permission','build','',42)");
                s.execute("INSERT INTO " + t.islands + " VALUES('test','owner','demo','mode',0,0,1,3,'ACTIVE',1,'classic',X'',0,701,0,9,'island')");
                s.update("INSERT INTO " + t.templates + " (island_id,templates_blob) VALUES('test',?)",
                        p -> p.setBytes(1, IslandTemplateCodec.encode(templates)));
                s.execute("INSERT INTO " + t.worldAccess + " VALUES('test','sky_end',0,'open',X'',X'')");
                s.execute("CREATE TABLE " + extra + "(a VARCHAR(128),b DOUBLE PRECISION,c BIGINT)");
                s.execute("INSERT INTO " + extra + " VALUES('test',-12.25,9000000000)");
            });
            var file = db.writeTransaction(s -> archive.capture(s, 10));
            Path directory = folder.resolve("backups");
            Path request = directory.resolve("restore.request");
            db.writeTransactionVoid(s -> {
                s.execute("DELETE FROM " + t.permissions);
                s.execute("DELETE FROM " + t.templates);
                s.execute("DELETE FROM " + extra);
            });
            for (var invalid : java.util.List.of(file, file + "|", file + "|invalid", UUID.randomUUID() + ".sky.gz|" + UUID.randomUUID())) {
                Files.writeString(request, invalid);
                assertThrows(UncheckedIOException.class, () -> db.writeTransactionVoid(s -> archive.restoreRequested(s)));
            }
            Files.writeString(request, file + "|" + UUID.randomUUID());
            db.writeTransactionVoid(s -> archive.restoreRequested(s));
            var bytes = db.read(s -> s.queryOne("SELECT templates_blob FROM " + t.templates,
                    SqlSession.ParamBinder.NONE, row -> row.getBytes(1)));
            assertEquals(templates, IslandTemplateCodec.decode(bytes));
            assertEquals("701/0/9/island", db.read(s -> s.queryOne(
                    "SELECT last_active_at,deleted_at,max_size_chunks,description FROM " + t.islands + " WHERE id='test'",
                    SqlSession.ParamBinder.NONE, r -> r.getLong(1) + "/" + r.getLong(2) + "/" + r.getInt(3) + "/" + r.getString(4))));
            String bad = "sky-backup-20000101-000000-00000001.sky.gz";
            var data = Files.readAllBytes(directory.resolve(file));
            Files.write(directory.resolve(bad), Arrays.copyOf(data, data.length - 6));
            Files.writeString(request, bad + "|" + UUID.randomUUID());
            assertThrows(UncheckedIOException.class, () -> db.writeTransactionVoid(s -> archive.restoreRequested(s)));
            Long number = db.read(s -> s.queryOne("SELECT c FROM " + extra + " WHERE b=-12.25", SqlSession.ParamBinder.NONE, row -> row.getLong(1)));
            assertEquals(9000000000L, number);
            Integer id = db.read(s -> s.queryOne("SELECT id FROM " + t.permissions, SqlSession.ParamBinder.NONE, row -> row.getInt(1)));
            assertEquals(42, id);
        }
    }

    @Test void brokenReferencesInAnInactiveModeRollBackRestore(@TempDir Path folder) {
        try (var io = new BackgroundIoExecutor("archive-invalid", 1);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("restore.db"), "archive"), io)) {
            var schema = new SkySchema(db);
            schema.migrate();
            var archive = new SkyArchive(schema, folder, io);
            var t = new PermissionTemplate("member", 100, TriStateBitSet.EMPTY, Map.of());
            var bytes = IslandTemplateCodec.encode(Map.of("member", t, "manager", t, "coop", t));
            var file = db.writeTransaction(s -> {
                s.execute("INSERT INTO " + schema.islands + " VALUES('a','b','demo','other',0,0,1,3,'SOFT_DELETED',1,'classic',X'',0,701,703,11,'archived')");
                s.update("INSERT INTO " + schema.templates + " VALUES('a',?)", p -> p.setBytes(1, bytes));
                s.execute("INSERT INTO " + schema.members + " VALUES('a','b',NULL,'owner',X'',0)");
                s.execute("INSERT INTO " + schema.coops + " VALUES('a','c',100,0,'missing',NULL,0,0,0)");
                return archive.capture(s, 2);
            });
            db.writeTransactionVoid(s -> s.execute("DELETE FROM " + schema.islands));
            archive.requestRestoreAsync(file).join();
            assertThrows(IllegalStateException.class, () -> db.writeTransaction(archive::restoreRequested));
            assertEquals(0, db.<Integer>read(s -> s.queryOne("SELECT COUNT(*) FROM " + schema.islands,
                    SqlSession.ParamBinder.NONE, row -> row.getInt(1))));
            assertTrue(Files.exists(folder.resolve("backups/restore.request")));
        }
    }
}
