package com.aether.core.db;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSection;
import com.aether.core.registry.AetherRegistry;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable connection pool specification for {@link DatabasePool} with declarative
 * {@link YamlCodec} parsing across SQLite WAL, MariaDB/MySQL, and PostgreSQL dialects.
 */
public record DatabaseConfig(
        SqlDialect dialect,
        String jdbcUrl,
        @Nullable String username,
        @Nullable String password,
        int readPoolSize,
        long busyTimeoutMs,
        String poolName,
        Map<String, String> tables
) {
    public static final int DEFAULT_READ_POOL_SIZE = 4;
    public static final int MAX_READ_POOL_SIZE = 64;
    public static final long DEFAULT_BUSY_TIMEOUT_MS = 5_000L;
    public static final long MIN_BUSY_TIMEOUT_MS = 100L;
    public static final long MAX_BUSY_TIMEOUT_MS = 60_000L;

    public DatabaseConfig(SqlDialect dialect, String jdbcUrl, @Nullable String username, @Nullable String password,
                          int readPoolSize, long busyTimeoutMs, String poolName) {
        this(dialect, jdbcUrl, username, password, readPoolSize, busyTimeoutMs, poolName, Map.of());
    }

    public DatabaseConfig {
        tables = Map.copyOf(tables);
        for (String name : tables.values()) validateIdentifier(name);
        Objects.requireNonNull(dialect, "dialect");
        Objects.requireNonNull(jdbcUrl, "jdbcUrl");
        Objects.requireNonNull(poolName, "poolName");
        if (jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("jdbcUrl must not be blank");
        }
        if (readPoolSize < 1 || readPoolSize > MAX_READ_POOL_SIZE) {
            throw new IllegalArgumentException("readPoolSize must be in [1, " + MAX_READ_POOL_SIZE + "]");
        }
        if (busyTimeoutMs < MIN_BUSY_TIMEOUT_MS || busyTimeoutMs > MAX_BUSY_TIMEOUT_MS) {
            throw new IllegalArgumentException("busyTimeoutMs must be in [" + MIN_BUSY_TIMEOUT_MS + ", " + MAX_BUSY_TIMEOUT_MS + "]");
        }
    }

    public static DatabaseConfig sqlite(Path databaseFile, String poolName) {
        Objects.requireNonNull(databaseFile, "databaseFile");
        String url = "jdbc:sqlite:" + databaseFile.toAbsolutePath();
        return new DatabaseConfig(
                SqlDialect.SQLITE, url, null, null, DEFAULT_READ_POOL_SIZE, DEFAULT_BUSY_TIMEOUT_MS, poolName
        );
    }

    /** Returns a declarative {@link YamlCodec} dispatching {@code type} across SQLite, MariaDB, and PostgreSQL. */
    public static YamlCodec<DatabaseConfig> codec(Path dataDir, String defaultFileName, String poolName) {
        Objects.requireNonNull(dataDir, "dataDir");
        Objects.requireNonNull(defaultFileName, "defaultFileName");
        Objects.requireNonNull(poolName, "poolName");
        YamlCodec<Integer> poolCodec = YamlCodec.intRange(1, MAX_READ_POOL_SIZE);
        YamlCodec<Long> timeoutCodec = YamlCodec.longRange(MIN_BUSY_TIMEOUT_MS, MAX_BUSY_TIMEOUT_MS);
        YamlCodec<Integer> portCodec = YamlCodec.intRange(1, 65_535);

        YamlCodec<DatabaseConfig> sqliteCodec = YamlCodec.record(
                YamlCodec.NON_BLANK_STRING.optional("file", defaultFileName),
                poolCodec.optional("pool-size", DEFAULT_READ_POOL_SIZE),
                timeoutCodec.optional("busy-timeout-ms", DEFAULT_BUSY_TIMEOUT_MS),
                YamlCodec.mapOf(YamlCodec.NON_BLANK_STRING).optional("tables", Map.of()),
                (file, pool, timeout, tables) -> new DatabaseConfig(
                        SqlDialect.SQLITE, "jdbc:sqlite:" + dataDir.resolve(file).toAbsolutePath(),
                        null, null, pool, timeout, poolName, tables
                )
        );
        YamlCodec<DatabaseConfig> mariaCodec = networkCodec(
                SqlDialect.MARIADB, "mariadb", 3306, "root", portCodec, poolCodec, timeoutCodec, poolName
        );
        YamlCodec<DatabaseConfig> postgresCodec = networkCodec(
                SqlDialect.POSTGRESQL, "postgresql", 5432, "postgres", portCodec, poolCodec, timeoutCodec, poolName
        );

        AetherRegistry<YamlCodec<? extends DatabaseConfig>> dialects = AetherRegistry.create("database-dialects");
        dialects.register("sqlite", sqliteCodec, "core", AetherRegistry.DEFAULT_PRIORITY, List.of());
        dialects.register("mariadb", mariaCodec, "core", AetherRegistry.DEFAULT_PRIORITY, List.of("mysql"));
        dialects.register("postgresql", postgresCodec, "core", AetherRegistry.DEFAULT_PRIORITY, List.of("postgres"));
        return YamlCodec.dispatch("type", dialects, "sqlite");
    }

    /** Convenience parser decoding {@code section} via {@link #codec}, throwing on validation errors. */
    public static DatabaseConfig fromYaml(YamlSection section, Path dataDir, String defaultFileName, String poolName) {
        return codec(dataDir, defaultFileName, poolName).decodeOrThrow(section);
    }

    private static YamlCodec<DatabaseConfig> networkCodec(
            SqlDialect dialect,
            String scheme,
            int defaultPort,
            String defaultUser,
            YamlCodec<Integer> portCodec,
            YamlCodec<Integer> poolCodec,
            YamlCodec<Long> timeoutCodec,
            String poolName
    ) {
        return YamlCodec.record(
                YamlCodec.NON_BLANK_STRING.optional("host", "127.0.0.1"),
                portCodec.optional("port", defaultPort),
                YamlCodec.NON_BLANK_STRING.required("database"),
                YamlCodec.STRING.optional("username", defaultUser),
                YamlCodec.STRING.optional("password", ""),
                poolCodec.optional("pool-size", DEFAULT_READ_POOL_SIZE),
                timeoutCodec.optional("busy-timeout-ms", DEFAULT_BUSY_TIMEOUT_MS),
                YamlCodec.mapOf(YamlCodec.NON_BLANK_STRING).optional("tables", Map.of()),
                (host, port, db, user, pass, pool, timeout, tables) -> new DatabaseConfig(
                        dialect, "jdbc:" + scheme + "://" + host + ":" + port + "/" + db,
                        user, pass, pool, timeout, poolName, tables
                )
        );
    }

    /** Restricts portable table names to simple ASCII identifiers. */
    public static void validateIdentifier(String name) {
        if (!name.matches("[A-Za-z][A-Za-z0-9_]{0,37}") || name.equalsIgnoreCase("aether_schema_migrations")
                || name.regionMatches(true, 0, "sqlite_", 0, 7)) {
            throw new IllegalArgumentException("Invalid or reserved SQL table identifier " + name);
        }
    }

    void prepareDirectory() {
        String prefix = "jdbc:sqlite:";
        if (dialect != SqlDialect.SQLITE || !jdbcUrl.startsWith(prefix)) return;
        String file = jdbcUrl.substring(prefix.length());
        if (file.startsWith("file:") || file.equals(":memory:")) return;
        Path parent = Path.of(file).getParent();
        if (parent == null) return;
        try {
            java.nio.file.Files.createDirectories(parent);
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException("Cannot create SQLite directory " + parent, failure);
        }
    }
}
