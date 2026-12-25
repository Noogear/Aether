package com.aether.core.kernel;

import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;

/**
 * Identifier for a topological reload stage executed by {@link ReloadGraph}.
 */
public final class StageId implements Comparable<StageId> {

    public static final StageId CORE_CONFIG = of("core_config");
    public static final StageId TEMPLATES = of("templates");
    public static final StageId GLOBAL_VARS = of("global_vars");
    public static final StageId LOCALE = of("locale");
    public static final StageId REGISTRIES = of("registries");
    public static final StageId ITEMS_BLOCKS = of("items_blocks");
    public static final StageId EXECUTION_SCRIPTS = of("execution_scripts");
    public static final StageId VIEWS = of("views");
    public static final StageId DOMAIN_CONTENT = of("domain_content");
    public static final StageId INTEGRATIONS = of("integrations");

    private final String value;

    private StageId(String value) {
        this.value = value;
    }

    public static StageId of(String raw) {
        Objects.requireNonNull(raw, "raw");
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) {
            throw new IllegalArgumentException("StageId must not be blank");
        }
        return new StageId(norm);
    }

    public String value() {
        return value;
    }

    @Override
    public int compareTo(StageId other) {
        return value.compareTo(other.value);
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof StageId stage && value.equals(stage.value);
    }

    @Override
    public int hashCode() {
        return value.hashCode();
    }

    @Override
    public String toString() {
        return value;
    }
}
