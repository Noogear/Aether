package com.aether.core.db;

import java.util.List;
import java.util.Objects;

/**
 * Monotonic forward-only SQL schema migration step executed inside a write transaction.
 */
public record SchemaMigration(int version, String description, List<String> statements) {
    public SchemaMigration {
        if (version <= 0) {
            throw new IllegalArgumentException("Migration version must be positive: " + version);
        }
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(statements, "statements");
        statements = List.copyOf(statements);
    }
}
