package com.aether.engine.text;

import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

import java.util.List;

/** Package-private layered combinator backing {@link TextParams#layered(TextParams, TextParams)}. */
record LayeredTextParams(TextParams primary, TextParams fallback) implements TextParams {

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
