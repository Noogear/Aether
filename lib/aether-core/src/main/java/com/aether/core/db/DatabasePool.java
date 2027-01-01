package com.aether.core.db;

import com.aether.core.contract.ThreadContracts.AsyncOnly;
import com.aether.core.exec.BackgroundIoExecutor;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * HikariCP-backed relational database pool integrated with Java 25 virtual-thread {@link BackgroundIoExecutor}.
 * <p>
 * For {@link SqlDialect#SQLITE}, separates a single-connection WAL writer pool from a concurrent read-only
 * reader pool to eliminate {@code SQLITE_BUSY} write contention while preserving concurrent reads.
 */
@AsyncOnly
public final class DatabasePool implements AutoCloseable {

    private static final String MIGRATION_TABLE_DDL = """
            CREATE TABLE IF NOT EXISTS aether_schema_migrations (
                namespace   VARCHAR(128) NOT NULL,
                version     INTEGER      NOT NULL,
                description TEXT         NOT NULL,
                applied_ms  BIGINT       NOT NULL,
                PRIMARY KEY (namespace, version)
            )
            """;

    private final DatabaseConfig config;
    private final BackgroundIoExecutor io;
    private final HikariDataSource writePool;
    private final HikariDataSource readPool;
    private final boolean separateReadPool;

    public DatabasePool(DatabaseConfig config, BackgroundIoExecutor io) {
        this.config = Objects.requireNonNull(config, "config");
        config.prepareDirectory();
        this.io = Objects.requireNonNull(io, "io");
        if (config.dialect() == SqlDialect.SQLITE) {
            this.writePool = new HikariDataSource(buildSqliteConfig(config, false));
            try {
                this.readPool = new HikariDataSource(buildSqliteConfig(config, true));
            } catch (Throwable failure) {
                this.writePool.close();
                throw failure;
            }
            this.separateReadPool = true;
        } else {
            this.writePool = new HikariDataSource(buildNetworkConfig(config));
            this.readPool = this.writePool;
            this.separateReadPool = false;
        }
    }

    /** Point-in-time utilization across distinct physical connection pools. */
    public record Utilization(int active, int total, int waiting) {}

    public Utilization utilization() {
        var writer = writePool.getHikariPoolMXBean();
        var reader = separateReadPool ? readPool.getHikariPoolMXBean() : null;
        return new Utilization(writer.getActiveConnections() + (reader == null ? 0 : reader.getActiveConnections()),
                writer.getTotalConnections() + (reader == null ? 0 : reader.getTotalConnections()),
                writer.getThreadsAwaitingConnection() + (reader == null ? 0 : reader.getThreadsAwaitingConnection()));
    }

    public SqlDialect dialect() {
        return config.dialect();
    }

    public <T> T writeTransaction(SqlSession.SqlWork<T> work) {
        Objects.requireNonNull(work, "work");
        try (Connection conn = writePool.getConnection()) {
            return runTransaction(conn, work);
        } catch (SQLException ex) {
            throw new UncheckedSqlException("Database write transaction failed in " + config.poolName(), ex);
        }
    }

    public void writeTransactionVoid(SqlSession.SqlVoidWork work) {
        Objects.requireNonNull(work, "work");
        writeTransaction(session -> {
            work.execute(session);
            return null;
        });
    }

    public <T> T read(SqlSession.SqlWork<T> work) {
        Objects.requireNonNull(work, "work");
        try (Connection conn = readPool.getConnection()) {
            return work.execute(new SqlSession(conn));
        } catch (SQLException ex) {
            throw new UncheckedSqlException("Database read failed in " + config.poolName(), ex);
        }
    }

    /** Keeps a multi-table export on one consistent snapshot without acquiring the SQLite writer. */
    public <T> T readSnapshot(SqlSession.SqlWork<T> work) {
        Objects.requireNonNull(work, "work");
        try (Connection conn = readPool.getConnection()) {
            if (dialect() != SqlDialect.SQLITE) conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            return runTransaction(conn, work);
        } catch (SQLException ex) {
            throw new UncheckedSqlException("Database snapshot failed in " + config.poolName(), ex);
        }
    }

    public <T> CompletableFuture<T> writeAsync(SqlSession.SqlWork<T> work) {
        return io.supply(() -> writeTransaction(work));
    }

    public CompletableFuture<Void> writeVoidAsync(SqlSession.SqlVoidWork work) {
        return io.run(() -> writeTransactionVoid(work));
    }

    public <T> CompletableFuture<T> readAsync(SqlSession.SqlWork<T> work) {
        return io.supply(() -> read(work));
    }

    /** Exactly counted results from the same read snapshot, including requests past the last row. */
    public record Page<T>(List<T> rows, int total) {}

    /** Supply the unordered SELECT and its ordering separately. The binder returns the first unused parameter. */
    public <T> CompletableFuture<Page<T>> readPage(String select, String orderBy, long offset, int limit,
                                                   java.util.function.ToIntFunction<SqlParams> bind, SqlSession.RowMapper<T> mapper) {
        if (offset < 0 || limit < 1) throw new IllegalArgumentException("Invalid page window");
        return io.supply(() -> readSnapshot(session -> {
            var rows = session.queryList(select + " ORDER BY " + orderBy + " LIMIT ? OFFSET ?", p -> {
                int next = bind.applyAsInt(p);
                p.setInt(next, limit).setLong(next + 1, offset);
            }, mapper);
            if (rows.size() < limit && (offset == 0 || !rows.isEmpty())) {
                return new Page<>(rows, Math.toIntExact(offset + rows.size()));
            }
            int count = Objects.requireNonNull(session.queryOne("SELECT COUNT(*) FROM (" + select + ") AS page_rows",
                    p -> bind.applyAsInt(p), r -> Math.toIntExact(r.getLong(1))));
            return new Page<>(rows, count);
        }));
    }

    /** Executes pending forward migrations atomically for this pool's default namespace. */
    public int migrate(List<SchemaMigration> migrations) {
        return migrate(config.poolName(), migrations);
    }

    /** Executes pending forward migrations atomically and idempotently under {@code namespace} on the pool IO bulkhead. */
    public CompletableFuture<Integer> migrateAsync(String namespace, List<SchemaMigration> migrations) {
        return io.supply(() -> migrate(namespace, migrations));
    }

    /** Executes pending forward migrations atomically and idempotently under {@code namespace}. */
    public int migrate(String namespace, List<SchemaMigration> migrations) {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(migrations, "migrations");
        String trimmed = namespace.strip();
        if (trimmed.isEmpty()) throw new IllegalArgumentException("Migration namespace must not be blank");
        List<SchemaMigration> ordered = migrations.stream()
                .sorted(Comparator.comparingInt(SchemaMigration::version))
                .toList();
        for (int i = 1, n = ordered.size(); i < n; i++) {
            int ver = ordered.get(i).version();
            if (ver == ordered.get(i - 1).version()) {
                throw new IllegalArgumentException("Duplicate migration version " + ver + " in namespace '" + trimmed + "'");
            }
        }
        return writeTransaction(session -> applyMigrations(session, trimmed, ordered));
    }

    @Override
    public void close() {
        if (separateReadPool) {
            readPool.close();
        }
        writePool.close();
    }

    private static int applyMigrations(SqlSession session, String namespace, List<SchemaMigration> ordered) {
        session.execute(MIGRATION_TABLE_DDL);
        Integer current = session.queryOne(
                "SELECT COALESCE(MAX(version), 0) FROM aether_schema_migrations WHERE namespace = ?",
                params -> params.setString(1, namespace),
                row -> row.getInt(1)
        );
        int appliedVersion = current != null ? current : 0;
        int executed = 0;
        for (SchemaMigration migration : ordered) {
            if (migration.version() <= appliedVersion) continue;
            for (String stmt : migration.statements()) session.execute(stmt);
            session.update(
                    "INSERT INTO aether_schema_migrations (namespace, version, description, applied_ms) VALUES (?, ?, ?, ?)",
                    params -> params.setString(1, namespace)
                            .setInt(2, migration.version())
                            .setString(3, migration.description())
                            .setLong(4, System.currentTimeMillis())
            );
            appliedVersion = migration.version();
            executed++;
        }
        return executed;
    }

    private static <T> T runTransaction(Connection conn, SqlSession.SqlWork<T> work) throws SQLException {
        boolean previousAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        Throwable primary = null;
        try {
            T result = work.execute(new SqlSession(conn));
            conn.commit();
            return result;
        } catch (Throwable failure) {
            primary = failure;
            rollbackQuietly(conn, failure);
            if (failure instanceof SQLException sqlEx) throw sqlEx;
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException("Transaction failed", failure);
        } finally {
            restoreAutoCommit(conn, previousAutoCommit, primary);
        }
    }

    private static void rollbackQuietly(Connection conn, Throwable primary) {
        try {
            conn.rollback();
        } catch (SQLException rollbackFailure) {
            primary.addSuppressed(rollbackFailure);
        }
    }

    private static void restoreAutoCommit(Connection conn, boolean previous, @Nullable Throwable primary) throws SQLException {
        try {
            conn.setAutoCommit(previous);
        } catch (SQLException resetEx) {
            if (primary != null) primary.addSuppressed(resetEx);
            else throw resetEx;
        }
    }

    private static HikariConfig buildSqliteConfig(DatabaseConfig cfg, boolean readOnly) {
        HikariConfig hc = new HikariConfig();
        hc.setPoolName(cfg.poolName() + (readOnly ? "-ro" : "-rw"));
        hc.setJdbcUrl(cfg.jdbcUrl());
        hc.setMaximumPoolSize(readOnly ? cfg.readPoolSize() : 1);
        hc.setMinimumIdle(1);
        hc.setConnectionTimeout(cfg.busyTimeoutMs() + 2_000L);
        hc.addDataSourceProperty("busy_timeout", String.valueOf(cfg.busyTimeoutMs()));
        hc.addDataSourceProperty("foreign_keys", "true");
        hc.addDataSourceProperty("temp_store", "MEMORY");
        if (readOnly) {
            hc.addDataSourceProperty("cache_size", "-16384");
            hc.setConnectionInitSql("PRAGMA query_only=ON");
        } else {
            hc.addDataSourceProperty("journal_mode", "WAL");
            // 交易库和物品库独立提交，任一写池都不能在 WAL 同步前向调用者确认成功。
            hc.addDataSourceProperty("synchronous", "FULL");
            hc.addDataSourceProperty("transaction_mode", "IMMEDIATE");
            hc.addDataSourceProperty("cache_size", "-32768");
            hc.setConnectionInitSql("PRAGMA wal_autocheckpoint=4000");
        }
        return hc;
    }

    private static HikariConfig buildNetworkConfig(DatabaseConfig cfg) {
        HikariConfig hc = new HikariConfig();
        hc.setPoolName(cfg.poolName());
        hc.setJdbcUrl(cfg.jdbcUrl());
        if (cfg.username() != null) hc.setUsername(cfg.username());
        if (cfg.password() != null) hc.setPassword(cfg.password());
        hc.setMaximumPoolSize(cfg.readPoolSize());
        hc.setMinimumIdle(Math.min(2, cfg.readPoolSize()));
        hc.setConnectionTimeout(cfg.busyTimeoutMs() + 2_000L);
        if (cfg.dialect() == SqlDialect.MARIADB) {
            hc.addDataSourceProperty("rewriteBatchedStatements", "true");
            hc.addDataSourceProperty("cachePrepStmts", "true");
            hc.addDataSourceProperty("prepStmtCacheSize", "250");
            hc.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        } else if (cfg.dialect() == SqlDialect.POSTGRESQL) {
            hc.addDataSourceProperty("reWriteBatchedInserts", "true");
            hc.addDataSourceProperty("prepareThreshold", "3");
        }
        return hc;
    }

    /** Immutable table overrides for statement compilation. */
    public java.util.Map<String, String> tables() { return config.tables(); }
}
