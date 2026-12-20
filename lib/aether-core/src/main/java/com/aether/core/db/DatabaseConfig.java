package com.aether.core.db;

import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Immutable connection pool specification for {@link DatabasePool}.
 */
public record DatabaseConfig(
        SqlDialect dialect,
        String jdbcUrl,
        @Nullable String username,
        @Nullable String password,
        int readPoolSize,
        long busyTimeoutMs,
        String poolName
) {
    public DatabaseConfig {
        Objects.requireNonNull(dialect, "dialect");
        Objects.requireNonNull(jdbcUrl, "jdbcUrl");
        Objects.requireNonNull(poolName, "poolName");
        if (jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("jdbcUrl must not be blank");
        }
        if (readPoolSize < 1) {
            throw new IllegalArgumentException("readPoolSize must be >= 1");
        }
        if (busyTimeoutMs < 100L) {
            throw new IllegalArgumentException("busyTimeoutMs must be >= 100");
        }
    }

    public static DatabaseConfig sqlite(Path databaseFile, String poolName) {
        Objects.requireNonNull(databaseFile, "databaseFile");
        String url = "jdbc:sqlite:" + databaseFile.toAbsolutePath();
        return new DatabaseConfig(SqlDialect.SQLITE, url, null, null, 4, 5_000L, poolName);
    }
}
