package com.aether.core.db;

import com.aether.core.exec.BackgroundIoExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

final class TableArchiveTest {
    @Test
    void roundTripsExtendedTypesAndBatchedRows(@TempDir Path tempDir) {
        try (var io = new BackgroundIoExecutor("archive-test", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(tempDir.resolve("archive.db"), "archive-test"), io)) {
            pool.writeTransactionVoid(s -> {
                s.update("CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT, flag BOOLEAN, amount NUMERIC, ts TIMESTAMP, payload BLOB)",
                        SqlSession.ParamBinder.NONE);
                for (int i = 0; i < 1200; i++) {
                    int id = i;
                    s.update("INSERT INTO items (id, name, flag, amount, ts, payload) VALUES (?, ?, ?, ?, ?, ?)",
                            p -> p.setInt(1, id).setString(2, "row-" + id).setBoolean(3, (id & 1) == 0)
                                    .setString(4, id == 0 ? null : "12.34").setLong(5, 1_700_000_000_000L + id)
                                    .setBytes(6, new byte[]{(byte) id}));
                }
            });
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pool.read(s -> {
                s.exportTables(List.of("items"), out);
                return null;
            });
            pool.writeTransactionVoid(s -> s.update("DELETE FROM items", SqlSession.ParamBinder.NONE));
            pool.writeTransactionVoid(s -> s.restoreTables(List.of("items"), new ByteArrayInputStream(out.toByteArray())));
            Integer count = pool.read(s -> s.queryOne("SELECT COUNT(*) FROM items", SqlSession.ParamBinder.NONE, r -> r.getInt(1)));
            assertEquals(1200, count);
            pool.read(s -> s.queryOne("SELECT name, flag, amount, ts FROM items WHERE id = 0",
                    SqlSession.ParamBinder.NONE, r -> {
                        assertEquals("row-0", r.getString(1));
                        assertEquals(true, r.getBoolean(2));
                        assertNull(r.nullableString(3));
                        return null;
                    }));
        }
    }

    @Test
    void resetsSqliteAutoIncrementSequenceAfterRestore(@TempDir Path tempDir) {
        try (var io = new BackgroundIoExecutor("archive-seq-test", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(tempDir.resolve("seq.db"), "archive-seq-test"), io)) {
            pool.writeTransactionVoid(s -> {
                s.update("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT)",
                        SqlSession.ParamBinder.NONE);
                for (int i = 1; i <= 5; i++) {
                    String label = "e-" + i;
                    s.update("INSERT INTO events (label) VALUES (?)", p -> p.setString(1, label));
                }
                s.update("DELETE FROM events WHERE id = 5", SqlSession.ParamBinder.NONE);
            });
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pool.read(s -> {
                s.exportTables(List.of("events"), out);
                return null;
            });
            pool.writeTransactionVoid(s -> s.update("DELETE FROM sqlite_sequence WHERE name='events'",
                    SqlSession.ParamBinder.NONE));
            pool.writeTransactionVoid(s -> s.restoreTables(List.of("events"), new ByteArrayInputStream(out.toByteArray())));
            pool.writeTransactionVoid(s -> s.update("INSERT INTO events (label) VALUES (?)", p -> p.setString(1, "next")));
            Integer nextId = pool.read(s -> s.queryOne("SELECT id FROM events WHERE label = ?",
                    p -> p.setString(1, "next"), r -> r.getInt(1)));
            assertEquals(5, nextId);
        }
    }
}
