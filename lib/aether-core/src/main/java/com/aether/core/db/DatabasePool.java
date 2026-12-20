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
                version     INTEGER PRIMARY KEY,
                description TEXT    NOT NULL,
                applied_ms  INTEGER NOT NULL
            )
            """;

    private final DatabaseConfig config;
    private final BackgroundIoExecutor io;
    private final HikariDataSource writePool;
    private final HikariDataSource readPool;
    private final boolean separateReadPool;

    public DatabasePool(DatabaseConfig config, BackgroundIoExecutor io) {
        this.config = Objects.requireNonNull(config, "config");
        this.io = Objects.requireNonNull(io, "io");
        if (config.dialect() == SqlDialect.SQLITE) {
            this.writePool = new HikariDataSource(buildSqliteConfig(config, false));
            this.readPool = new HikariDataSource(buildSqliteConfig(config, true));
            this.separateReadPool = true;
        } else {
            this.writePool = new HikariDataSource(buildNetworkConfig(config));
            this.readPool = this.writePool;
            this.separateReadPool = false;
        }
    }

    public SqlDialect dialect() {
        return config.dialect();
    }

    public <T> T writeTransaction(SqlSession.SqlWork<T> work) {
        Objects.requireNonNull(work, "work");
        try (Connection conn = writePool.getConnection()) {
            return runTransaction(conn, work);
        } catch (SQLException ex) {
            throw new IllegalStateException("Database write transaction failed in " + config.poolName(), ex);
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
            throw new IllegalStateException("Database read failed in " + config.poolName(), ex);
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

    /** Executes pending forward migrations atomically and idempotently in ascending version order. */
    public int migrate(List<SchemaMigration> migrations) {
        Objects.requireNonNull(migrations, "migrations");
        List<SchemaMigration> ordered = migrations.stream()
                .sorted(Comparator.comparingInt(SchemaMigration::version))
                .toList();
        return writeTransaction(session -> applyMigrations(session, ordered));
    }

    @Override
    public void close() {
        if (separateReadPool) {
            readPool.close();
        }
        writePool.close();
    }

    private static int applyMigrations(SqlSession session, List<SchemaMigration> ordered) {
        session.execute(MIGRATION_TABLE_DDL);
        Integer current = session.queryOne(
                "SELECT COALESCE(MAX(version), 0) FROM aether_schema_migrations",
                SqlSession.ParamBinder.NONE,
                row -> row.getInt(1)
        );
        int appliedVersion = current != null ? current : 0;
        int executed = 0;
        for (SchemaMigration migration : ordered) {
            if (migration.version() <= appliedVersion) {
                continue;
            }
            for (String stmt : migration.statements()) {
                session.execute(stmt);
            }
            session.update(
                    "INSERT INTO aether_schema_migrations (version, description, applied_ms) VALUES (?, ?, ?)",
                    params -> params.setInt(1, migration.version())
                            .setString(2, migration.description())
                            .setLong(3, System.currentTimeMillis())
            );
            appliedVersion = migration.version();
            executed++;
        }
        return executed;
    }

    private static <T> T runTransaction(Connection conn, SqlSession.SqlWork<T> work) throws SQLException {
        boolean previousAutoCommit = conn.getAutoCommit();
        conn.setAutoCommit(false);
        try {
            T result = work.execute(new SqlSession(conn));
            conn.commit();
            return result;
        } catch (Throwable failure) {
            try {
                conn.rollback();
            } catch (SQLException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            if (failure instanceof SQLException sqlEx) throw sqlEx;
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException("Transaction failed", failure);
        } finally {
            conn.setAutoCommit(previousAutoCommit);
        }
    }

    private static HikariConfig buildSqliteConfig(DatabaseConfig cfg, boolean readOnly) {
        HikariConfig hc = new HikariConfig();
        hc.setPoolName(cfg.poolName() + (readOnly ? "-ro" : "-rw"));
        hc.setJdbcUrl(cfg.jdbcUrl());
        hc.setMaximumPoolSize(readOnly ? cfg.readPoolSize() : 1);
        hc.setMinimumIdle(1);
        hc.setConnectionTimeout(cfg.busyTimeoutMs() + 2_000L);
        String init = "PRAGMA journal_mode=WAL; PRAGMA busy_timeout=" + cfg.busyTimeoutMs()
                + "; PRAGMA temp_store=MEMORY; PRAGMA foreign_keys=ON; "
                + (readOnly
                ? "PRAGMA query_only=ON; PRAGMA cache_size=-16384;"
                : "PRAGMA synchronous=NORMAL; PRAGMA wal_autocheckpoint=4000; PRAGMA cache_size=-32768;");
        hc.setConnectionInitSql(init);
        return hc;
    }

    private static HikariConfig buildNetworkConfig(DatabaseConfig cfg) {
        HikariConfig hc = new HikariConfig();
        hc.setPoolName(cfg.poolName());
        hc.setJdbcUrl(cfg.jdbcUrl());
        if (cfg.username() != null) hc.setUsername(cfg.username());
        if (cfg.password() != null) hc.setPassword(cfg.password());
        hc.setMaximumPoolSize(Math.max(4, cfg.readPoolSize()));
        hc.setMinimumIdle(2);
        hc.setConnectionTimeout(cfg.busyTimeoutMs() + 2_000L);
        return hc;
    }
}
