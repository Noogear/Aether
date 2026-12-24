package com.aether.sky.app.storage;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlSession;
import com.aether.core.exec.BackgroundIoExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SkyArchiveTest {
    @Test void restoresTemplatesAndExtensionsAndRollsBackCorruption(@TempDir Path folder) throws IOException {
        try (var io = new BackgroundIoExecutor("sky-test", 2);
             var db = new DatabasePool(DatabaseConfig.sqlite(folder.resolve("test.db"), "archive"), io)) {
            var t = new SkySchema(db);
            t.migrate();
            String extra = t.extension("sky_test");
            var archive = new SkyArchive(t, folder);
            db.writeTransactionVoid(s -> {
                s.execute("INSERT INTO " + t.permissions + " VALUES('permission','build','',42)");
                s.execute("INSERT INTO " + t.templates + " VALUES('test','ROLE',NULL,X'0001FF')");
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
            Files.writeString(request, file + "|" + UUID.randomUUID());
            db.writeTransactionVoid(s -> archive.restoreRequested(s, 10));
            byte[] bits = db.read(s -> s.queryOne("SELECT entries_bits FROM " + t.templates, SqlSession.ParamBinder.NONE, row -> row.getBytes(1)));
            assertArrayEquals(new byte[]{0, 1, -1}, bits);
            String bad = UUID.randomUUID() + ".sky.gz";
            var data = Files.readAllBytes(directory.resolve(file));
            Files.write(directory.resolve(bad), Arrays.copyOf(data, data.length - 6));
            Files.writeString(request, bad + "|" + UUID.randomUUID());
            assertThrows(UncheckedIOException.class, () -> db.writeTransactionVoid(s -> archive.restoreRequested(s, 10)));
            Long number = db.read(s -> s.queryOne("SELECT c FROM " + extra + " WHERE b=-12.25", SqlSession.ParamBinder.NONE, row -> row.getLong(1)));
            assertEquals(9000000000L, number);
            Integer id = db.read(s -> s.queryOne("SELECT id FROM " + t.permissions, SqlSession.ParamBinder.NONE, row -> row.getInt(1)));
            assertEquals(42, id);
        }
    }
}
