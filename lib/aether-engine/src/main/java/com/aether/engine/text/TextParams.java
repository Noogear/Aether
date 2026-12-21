package com.aether.engine.text;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Structured parameter provider for {@link CompiledRichText} supporting scalar strings, lossless
 * Adventure {@link Component} values, multi-line {@code List<Component>} expansions, and untrusted
 * input markers blocking MiniMessage and legacy formatting injection.
 */
@ThreadSafe
public interface TextParams {

    TextParams EMPTY = key -> null;

    /** Resolves a scalar string value for {@code key}, or {@code null} when unbound. */
    @Nullable String string(String key);

    /** Resolves a pre-styled Adventure {@link Component} for {@code key}, or {@code null} when absent. */
    default @Nullable Component component(String key) { return null; }

    /** Resolves a multi-line {@link Component} expansion (e.g. {@code item.lore}), or {@code null}. */
    default @Nullable List<Component> lines(String key) { return null; }

    /** Returns {@code true} if {@code string(key)} holds untrusted user text that must be rendered literally. */
    default boolean isUntrusted(String key) { return false; }

    /** Wraps an immutable string map as a {@link TextParams} provider. */
    static TextParams ofMap(Map<String, String> values) {
        Objects.requireNonNull(values, "values");
        if (values.isEmpty()) return EMPTY;
        Map<String, String> snapshot = Map.copyOf(values);
        return snapshot::get;
    }

    /** Wraps a map of untrusted user strings rendered strictly via {@link Component#text(String)}. */
    static TextParams ofUntrustedMap(Map<String, String> values) {
        Objects.requireNonNull(values, "values");
        if (values.isEmpty()) return EMPTY;
        Map<String, String> snapshot = Map.copyOf(values);
        return new TextParams() {
            @Override public @Nullable String string(String key) { return snapshot.get(key); }
            @Override public boolean isUntrusted(String key) { return snapshot.containsKey(key); }
        };
    }

    /** Composes two providers where {@code primary} takes strict precedence over {@code fallback}. */
    static TextParams layered(@Nullable TextParams primary, @Nullable TextParams fallback) {
        if (primary == null || primary == EMPTY) return fallback != null ? fallback : EMPTY;
        if (fallback == null || fallback == EMPTY) return primary;
        return new LayeredParams(primary, fallback);
    }

    /** Package-private layered combinator avoiding anonymous class bloat. */
    record LayeredParams(TextParams primary, TextParams fallback) implements TextParams {
        @Override
        public @Nullable String string(String key) {
            String val = primary.string(key);
            return val != null ? val : fallback.string(key);
        }

        @Override
        public @Nullable Component component(String key) {
            Component val = primary.component(key);
            if (val != null) return val;
            if (primary.string(key) != null) return null;
            return fallback.component(key);
        }

        @Override
        public @Nullable List<Component> lines(String key) {
            List<Component> val = primary.lines(key);
            return val != null ? val : fallback.lines(key);
        }

        @Override
        public boolean isUntrusted(String key) {
            if (primary.string(key) != null || primary.component(key) != null) return primary.isUntrusted(key);
            return fallback.isUntrusted(key);
        }
    }
}
