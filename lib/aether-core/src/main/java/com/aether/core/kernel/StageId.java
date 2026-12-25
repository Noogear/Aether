package com.aether.core.kernel;

import java.util.Locale;
import java.util.Objects;

/**
 * Identifier for a topological reload stage executed by {@link ReloadGraph}.
 */
public record StageId(String value) implements Comparable<StageId> {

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

    public StageId {
        Objects.requireNonNull(value, "value");
        value = value.strip().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            throw new IllegalArgumentException("StageId must not be blank");
        }
    }

    public static StageId of(String raw) {
        return new StageId(raw);
    }

    @Override
    public int compareTo(StageId other) {
        return value.compareTo(other.value);
    }

    @Override
    public String toString() {
        return value;
    }
}
