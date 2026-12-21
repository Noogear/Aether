package com.aether.core.db;

import com.aether.core.config.YamlSection;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.Locale;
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

    /** Declarative multi-dialect YAML factory shared across all V3 plugins (SQLite WAL / MariaDB / PostgreSQL). */
    public static DatabaseConfig fromYaml(YamlSection section, Path dataDir, String defaultFileName, String poolName) {
        Objects.requireNonNull(section, "section");
        Objects.requireNonNull(dataDir, "dataDir");
        String rawType = section.string("type", "sqlite").strip().toUpperCase(Locale.ROOT);
        int readPool = section.intValue("pool-size", 4);
        long timeoutMs = section.longValue("busy-timeout-ms", 5_000L);
        return switch (rawType) {
            case "MARIADB", "MYSQL" -> {
                String host = section.string("host", "127.0.0.1");
                int port = section.intValue("port", 3306);
                String db = section.requireString("database");
                String url = "jdbc:mariadb://" + host + ":" + port + "/" + db;
                yield new DatabaseConfig(SqlDialect.MARIADB, url, section.string("username", "root"),
                        section.string("password", ""), readPool, timeoutMs, poolName);
            }
            case "POSTGRESQL", "POSTGRES" -> {
                String host = section.string("host", "127.0.0.1");
                int port = section.intValue("port", 5432);
                String db = section.requireString("database");
                String url = "jdbc:postgresql://" + host + ":" + port + "/" + db;
                yield new DatabaseConfig(SqlDialect.POSTGRESQL, url, section.string("username", "postgres"),
                        section.string("password", ""), readPool, timeoutMs, poolName);
            }
            case "SQLITE" -> {
                Path file = dataDir.resolve(section.string("file", defaultFileName));
                yield new DatabaseConfig(SqlDialect.SQLITE, "jdbc:sqlite:" + file.toAbsolutePath(),
                        null, null, readPool, timeoutMs, poolName);
            }
            default -> throw new IllegalArgumentException(
                    "Unsupported database type '" + rawType + "' (expected sqlite, mariadb, mysql, or postgresql)"
            );
        };
    }
}
