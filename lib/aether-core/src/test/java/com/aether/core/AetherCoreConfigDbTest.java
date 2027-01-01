package com.aether.core;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlDialect;
import com.aether.core.db.SqlSession;
import com.aether.core.db.WriteBehindBatcher;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ReloadReport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherCoreConfigDbTest {

    @Test
    void publicationWaitsForLateMigrationsAndPropagatesFailure() {
        var registry = new SharedDatabaseRegistry();
        var handle = new SharedDatabaseRegistry.Handle() {
            public DatabasePool pool() { throw new UnsupportedOperationException(); }
            public String table(String name) { return name; }
            public com.aether.core.kernel.ResourceScope.Registration registerTable(
                    String name, List<String> deps, SqlSession.SqlVoidWork loader) { return () -> {}; }
        };
        var count = new AtomicInteger();
        var pending = new java.util.concurrent.CompletableFuture<Void>();
        registry.onPublish("sky", db -> count.incrementAndGet());
        try (var publication = registry.publish("sky", handle)) {
            registry.onPublishAsync("sky", db -> pending);
            var ready = registry.initialized("sky");
            assertFalse(ready.isDone());
            pending.completeExceptionally(new IllegalStateException("migration"));
            assertTrue(ready.isCompletedExceptionally());
            assertThrows(IllegalStateException.class, () -> registry.onPublish("sky", db -> count.incrementAndGet()));
            var late = new java.util.concurrent.CompletableFuture<Void>();
            try (var registration = registry.attachAsync("sky", db -> {
                assertEquals(handle, db);
                count.incrementAndGet();
                return late;
            })) {
                assertEquals(2, count.get());
                assertTrue(registry.initialized("sky").isCompletedExceptionally());
                late.complete(null);
            }
        }
        var next = registry.publish("sky", handle);
        var blocked = new java.util.concurrent.CompletableFuture<Void>();
        registry.onPublishAsync("sky", db -> blocked);
        var ready = registry.initialized("sky");
        assertFalse(ready.isDone());
        next.close();
        assertTrue(ready.isCompletedExceptionally());
        assertEquals(3, count.get());
    }

    @Test
    void yamlConfigSupportsDotPathsFlattenAndTwoPhaseAtomicReload(@TempDir Path tempDir) throws Exception {
        Path cfgFile = tempDir.resolve("config.yml");
        String defaultYaml = """
                pay-threshold: 100000
                currencies:
                  coins:
                    symbol: "C"
                    scale: 2
                    payable: true
                messages:
                  prefix: "<gold>[Eco]</gold>"
                  paid: "<green>Sent <amount></green>"
                """;
        ConfigHandle<YamlSection> handle = ConfigHandle.builder(
                        "economy-config", cfgFile, (section, ignored) -> section
                )
                .defaultResource(() -> new ByteArrayInputStream(defaultYaml.getBytes(StandardCharsets.UTF_8)))
                .build();
        assertTrue(Files.exists(cfgFile));
        assertEquals(100000L, handle.get().longValue("pay-threshold", 0L));
        assertEquals(2, handle.get().intValue("currencies.coins.scale", 0));
        assertTrue(handle.get().boolValue("currencies.coins.payable", false));
        Map<String, String> flat = handle.get().section("messages").flattenStrings();
        assertEquals("<gold>[Eco]</gold>", flat.get("prefix"));
        assertEquals("<green>Sent <amount></green>", flat.get("paid"));

        try (ComponentContainer container = ComponentContainer.root("CfgTest", ex -> {
            throw new AssertionError(ex);
        })) {
            container.register(ConfigHandle.class, handle);
            // Write updated valid config and reload atomically
            Files.writeString(cfgFile, "pay-threshold: 250000\n", StandardCharsets.UTF_8);
            assertInstanceOf(ReloadReport.Success.class, container.reloadAll());
            assertEquals(250000L, handle.get().longValue("pay-threshold", 0L));

            // Write broken YAML -> reload must fail in prepare phase without corrupting current snapshot
            Files.writeString(cfgFile, "not_a_mapping_scalar_only\n", StandardCharsets.UTF_8);
            ReloadReport.Failure failure = assertInstanceOf(ReloadReport.Failure.class, container.reloadAll());
            assertEquals("prepare", failure.phase());
            assertEquals(250000L, handle.get().longValue("pay-threshold", 0L));
            assertThrows(IllegalArgumentException.class, () -> new ReloadReport.Failure("  ", List.of("err"), 1L));
        }
        assertEquals(YamlSection.EMPTY, YamlLoader.parseString("   "));

        YamlSection dbYaml = YamlLoader.parseString("""
                db:
                  type: postgresql
                  host: db.internal
                  port: 5433
                  database: aether_prod
                  username: svc
                  password: secret
                  pool-size: 8
                """);
        DatabaseConfig pg = DatabaseConfig.fromYaml(dbYaml.section("db"), tempDir, "fallback.db", "prod-pool");
        assertEquals(SqlDialect.POSTGRESQL, pg.dialect());
        assertEquals("jdbc:postgresql://db.internal:5433/aether_prod", pg.jdbcUrl());
        assertEquals(8, pg.readPoolSize());

        ConfigDiagnostics badDbDiag = new ConfigDiagnostics();
        assertNull(DatabaseConfig.codec(tempDir, "fallback.db", "bad").decode(YamlLoader.parseString("""
                type: postgre
                port: 99999
                """), badDbDiag));
        assertTrue(badDbDiag.hasErrors());
        assertTrue(badDbDiag.entries().getFirst().message().contains("postgresql"));
    }

    @Test
    void sqliteWalDatabasePoolRunsMigrationsConcurrentReadsAndWriteBehindBatcher(@TempDir Path tempDir) throws Exception {
        Path dbFile = tempDir.resolve("ledger.db");
        List<SchemaMigration> migrations = List.of(
                new SchemaMigration(1, "init_balances", List.of(
                        """
                        CREATE TABLE IF NOT EXISTS balances (
                            owner TEXT PRIMARY KEY,
                            minor INTEGER NOT NULL
                        ) WITHOUT ROWID
                        """
                ))
        );
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("db-test-io", 8);
             DatabasePool pool = new DatabasePool(DatabaseConfig.sqlite(dbFile, "eco-test"), io)) {
            // Verify SQLite PRAGMAs actually took effect on both writer and reader pools
            assertEquals(Integer.valueOf(2), pool.writeTransaction(s -> s.queryOne("PRAGMA synchronous", SqlSession.ParamBinder.NONE, r -> r.getInt(1))));
            assertEquals("wal", pool.writeTransaction(s -> s.queryOne("PRAGMA journal_mode", SqlSession.ParamBinder.NONE, r -> r.getString(1))).toLowerCase());
            assertEquals(Integer.valueOf(1), pool.writeTransaction(s -> s.queryOne("PRAGMA foreign_keys", SqlSession.ParamBinder.NONE, r -> r.getInt(1))));
            assertEquals(Integer.valueOf(5_000), pool.writeTransaction(s -> s.queryOne("PRAGMA busy_timeout", SqlSession.ParamBinder.NONE, r -> r.getInt(1))));
            assertEquals(Integer.valueOf(1), pool.read(s -> s.queryOne("PRAGMA query_only", SqlSession.ParamBinder.NONE, r -> r.getInt(1))));
            assertEquals(Integer.valueOf(1), pool.read(s -> s.queryOne("PRAGMA foreign_keys", SqlSession.ParamBinder.NONE, r -> r.getInt(1))));

            // Multi-namespace migrations on a shared DB must not collide; duplicate versions fail fast
            assertEquals(1, pool.migrate("plugin-a", migrations));
            assertEquals(0, pool.migrate("plugin-a", migrations));
            assertThrows(IllegalArgumentException.class, () -> pool.migrate("plugin-dup", List.of(
                    new SchemaMigration(1, "a", List.of("CREATE TABLE t1 (id INTEGER)")),
                    new SchemaMigration(1, "b", List.of("CREATE TABLE t2 (id INTEGER)"))
            )));
            assertEquals(1, pool.migrate("plugin-b", List.of(new SchemaMigration(1, "other_table", List.of(
                    "CREATE TABLE IF NOT EXISTS other_kv (k TEXT PRIMARY KEY, flag INTEGER NOT NULL, opt_num INTEGER, opt_long BIGINT, opt_dbl REAL, opt_bool INTEGER)"
            )))));
            pool.writeTransactionVoid(s -> s.update(
                    "INSERT INTO other_kv (k, flag, opt_num, opt_long, opt_dbl, opt_bool) VALUES (?, ?, ?, ?, ?, ?)",
                    p -> p.setString(1, "row1").setBoolean(2, true).setNullableInt(3, null).setNullableLong(4, 42L).setNullableDouble(5, null).setNullableBoolean(6, null)
            ));
            pool.writeTransactionVoid(s -> s.update(
                    "INSERT INTO other_kv (k, flag, opt_num, opt_long, opt_dbl, opt_bool) VALUES (?, ?, ?, ?, ?, ?)",
                    p -> p.setString(1, "row2").setBoolean(2, false).setNullableInt(3, 7).setNullableLong(4, null).setNullableDouble(5, 1.5D).setNullableBoolean(6, Boolean.TRUE)
            ));
            pool.read(s -> s.queryOne("SELECT flag, opt_num, opt_long, opt_dbl, opt_bool FROM other_kv WHERE k = ?",
                    p -> p.setString(1, "row1"),
                    r -> {
                        assertTrue(r.getBoolean(1));
                        assertNull(r.nullableInt(2));
                        assertEquals(Long.valueOf(42L), r.nullableLong(3));
                        assertNull(r.nullableDouble(4));
                        assertNull(r.nullableBoolean(5));
                        return Boolean.TRUE;
                    }));
            pool.read(s -> s.queryOne("SELECT flag, opt_bool FROM other_kv WHERE k = ?",
                    p -> p.setString(1, "row2"),
                    r -> {
                        assertFalse(r.getBoolean(1));
                        assertEquals(Boolean.TRUE, r.nullableBoolean(2));
                        return Boolean.TRUE;
                    }));

            AtomicInteger batchesWritten = new AtomicInteger();
            try (WriteBehindBatcher<Map.Entry<String, Long>> batcher = new WriteBehindBatcher<>(
                    io,
                    4,
                    3,
                    batch -> {
                        pool.writeTransactionVoid(session -> session.batch(
                                "INSERT INTO balances (owner, minor) VALUES (?, ?) ON CONFLICT(owner) DO UPDATE SET minor = excluded.minor",
                                batch,
                                (ps, entry) -> {
                                    ps.setString(1, entry.getKey());
                                    ps.setLong(2, entry.getValue());
                                }
                        ));
                        batchesWritten.incrementAndGet();
                    },
                    ex -> {
                        throw new AssertionError(ex);
                    }
            )) {
                for (int i = 0; i < 10; i++) {
                    batcher.enqueue(Map.entry("player-" + i, (i + 1) * 100L));
                }
            } // close() guarantees full synchronous drain

            assertTrue(batchesWritten.get() >= 1);
            Long sum = pool.readAsync(session -> session.queryOne(
                    "SELECT SUM(minor) FROM balances",
                    SqlSession.ParamBinder.NONE,
                    rs -> rs.getLong(1)
            )).get(5, TimeUnit.SECONDS);
            assertEquals(5500L, sum);
        }
    }

    @org.junit.jupiter.api.Test
    void failedBatchRetriesWithoutAnotherWrite() throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var persisted = new java.util.concurrent.CompletableFuture<Integer>();
        try (var io = new BackgroundIoExecutor("recovery", 1);
             var writer = new WriteBehindBatcher<Integer>(io, 1, 1, batch -> {
                 if (attempts.incrementAndGet() == 1) throw new IllegalStateException("offline");
                 persisted.complete(batch.getFirst());
             }, ignored -> {})) {
            writer.enqueue(123);
            assertEquals(123, persisted.get(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(2, attempts.get());
        }
    }

    @Test
    void receiptStopsBeforeAnUnrelatedBatch() {
        var writes = new java.util.ArrayList<Integer>();
        try (var io = new BackgroundIoExecutor("receipt", 1);
             var writer = new WriteBehindBatcher<Integer>(io, 1, 100, writes::addAll, ex -> { throw new AssertionError(ex); })) {
            writer.enqueue(1);
            writer.enqueue(2);
            assertEquals(1, writer.flushWhile(writes::isEmpty));
            assertEquals(0, writer.flushWhile(writes::isEmpty));
            assertEquals(java.util.List.of(1), writes);
            assertEquals(1, writer.pendingEstimate());
        }
        assertEquals(java.util.List.of(1, 2), writes);
    }

    @Test
    void periodicFlushAvoidsEmptySubmissionAndExplicitBarrierStillCommits() throws Exception {
        var writes = new java.util.concurrent.atomic.AtomicInteger();
        var errors = new java.util.concurrent.atomic.AtomicInteger();
        try (var io = new BackgroundIoExecutor("periodic", 1);
             var writer = new WriteBehindBatcher<Integer>(io, 4, 4,
                     batch -> writes.addAndGet(batch.size()), failure -> errors.incrementAndGet())) {
            writer.enqueue(1);
            writer.flushIfPending();
            writer.flushIfPending();
            writer.flushAsync().get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1, writes.get());
            assertEquals(0, writer.pendingEstimate());
            io.close();
            writer.flushIfPending();
            assertEquals(0, errors.get());
        }
    }
}
