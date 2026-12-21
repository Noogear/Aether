package com.aether.core.config;

import java.util.Objects;

/**
 * Immutable load options controlling {@link YamlLoader} interpolation and 1-based span tracking.
 * Replaces telescoping parameter overloads with one explicit, self-documenting value type.
 */
public record YamlLoadOptions(ConfigInterpolator interpolator, boolean trackSpans) {

    /** Raw parse with 1-based line/column tracking enabled and interpolation disabled. */
    public static final YamlLoadOptions DEFAULT = new YamlLoadOptions(ConfigInterpolator.DISABLED, true);

    /** Standard config parse with environment interpolation and 1-based line/column tracking enabled. */
    public static final YamlLoadOptions WITH_ENV = new YamlLoadOptions(ConfigInterpolator.ENV, true);

    /** Maximum-throughput raw parse skipping AST span table construction. */
    public static final YamlLoadOptions FAST_NO_SPANS = new YamlLoadOptions(ConfigInterpolator.DISABLED, false);

    public YamlLoadOptions {
        Objects.requireNonNull(interpolator, "interpolator");
    }

    public static YamlLoadOptions of(ConfigInterpolator interpolator, boolean trackSpans) {
        return new YamlLoadOptions(interpolator, trackSpans);
    }

    public YamlLoadOptions withInterpolator(ConfigInterpolator next) {
        return new YamlLoadOptions(next, trackSpans);
    }

    public YamlLoadOptions withTrackSpans(boolean enabled) {
        return new YamlLoadOptions(interpolator, enabled);
    }
}
