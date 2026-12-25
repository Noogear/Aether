package com.aether.core.execution;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;

/**
 * Immutable compiled argument bag passed to {@link ConditionType} extensions.
 */
@ThreadSafe
public final class CompiledArgs {

    public static final CompiledArgs EMPTY = new CompiledArgs(Map.of(), true, 0);

    private final Map<String, CompiledText> values;
    private final boolean allStatic;
    private final int estimatedCost;

    private CompiledArgs(Map<String, CompiledText> values, boolean allStatic, int estimatedCost) {
        this.values = values;
        this.allStatic = allStatic;
        this.estimatedCost = estimatedCost;
    }

    public static CompiledArgs of(Map<String, CompiledText> values) {
        Objects.requireNonNull(values, "values");
        if (values.isEmpty()) {
            return EMPTY;
        }
        Map<String, CompiledText> copy = Map.copyOf(values);
        boolean staticFlag = true;
        int cost = 0;
        for (CompiledText text : copy.values()) {
            if (!text.isStatic()) {
                staticFlag = false;
                cost += (text.hasParams() ? 2 : 0) + text.placeholderCount() * 10;
            }
        }
        return new CompiledArgs(copy, staticFlag, cost);
    }

    public boolean isEmpty() { return values.isEmpty(); }
    public boolean isStatic() { return allStatic; }
    public int estimatedCost() { return estimatedCost; }
    public Map<String, CompiledText> rawMap() { return values; }

    public @Nullable String string(String key, ExecutionContext ctx) {
        CompiledText text = values.get(key);
        return text != null ? text.evaluate(ctx) : null;
    }

    public String optionalString(String key, ExecutionContext ctx, String defaultValue) {
        String resolved = string(key, ctx);
        return resolved != null ? resolved : defaultValue;
    }

    public @Nullable Integer tryInt(String key, ExecutionContext ctx) {
        String resolved = string(key, ctx);
        return resolved == null ? null : ConditionExpr.parseStrictInt(resolved.strip());
    }

    public int intValue(String key, ExecutionContext ctx, int defaultValue) {
        String resolved = string(key, ctx);
        if (resolved == null) {
            return defaultValue;
        }
        Integer parsed = ConditionExpr.parseStrictInt(resolved.strip());
        if (parsed == null) {
            throw new IllegalArgumentException("Invalid integer argument '" + key + "': " + resolved);
        }
        return parsed;
    }

    public @Nullable Double tryDouble(String key, ExecutionContext ctx) {
        String resolved = string(key, ctx);
        return resolved == null ? null : ConditionExpr.parseFiniteDouble(resolved.strip());
    }

    public double doubleValue(String key, ExecutionContext ctx, double defaultValue) {
        String resolved = string(key, ctx);
        if (resolved == null) {
            return defaultValue;
        }
        Double parsed = ConditionExpr.parseFiniteDouble(resolved.strip());
        if (parsed == null) {
            throw new IllegalArgumentException("Invalid number argument '" + key + "': " + resolved);
        }
        return parsed;
    }

    public boolean boolValue(String key, ExecutionContext ctx, boolean defaultValue) {
        String resolved = string(key, ctx);
        if (resolved == null) {
            return defaultValue;
        }
        String trimmed = resolved.strip();
        if ("true".equalsIgnoreCase(trimmed)) {
            return true;
        }
        if ("false".equalsIgnoreCase(trimmed)) {
            return false;
        }
        throw new IllegalArgumentException("Invalid boolean argument '" + key + "': " + resolved);
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        return obj instanceof CompiledArgs other && values.equals(other.values);
    }

    @Override
    public int hashCode() {
        return values.hashCode();
    }
}
