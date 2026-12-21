package com.aether.core.config;

import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Pure, non-mutating environment / property interpolator for parsed YAML trees.
 * Supports {@code ${VAR}}, {@code ${VAR:default}} (including nested defaults), and literal escape
 * {@code $${VAR}} without ever writing expanded secrets back to disk.
 */
public final class ConfigInterpolator {

    private static final int MAX_DEPTH = 16;

    /** Disabled pass-through interpolator performing zero substitutions. */
    public static final ConfigInterpolator DISABLED = new ConfigInterpolator(null, false);

    /** Standard environment variable interpolator ({@link System#getenv(String)}), failing on missing vars without defaults. */
    public static final ConfigInterpolator ENV = new ConfigInterpolator(System::getenv, true);

    /** Checks {@link System#getenv(String)} first, then {@link System#getProperty(String)}. */
    public static final ConfigInterpolator ENV_AND_SYSTEM = new ConfigInterpolator(key -> {
        String env = System.getenv(key);
        return env != null ? env : System.getProperty(key);
    }, true);

    private final @Nullable Function<String, @Nullable String> lookup;
    private final boolean failOnMissing;

    private ConfigInterpolator(@Nullable Function<String, @Nullable String> lookup, boolean failOnMissing) {
        this.lookup = lookup;
        this.failOnMissing = failOnMissing;
    }

    public static ConfigInterpolator of(Function<String, @Nullable String> lookup) {
        return of(lookup, true);
    }

    public static ConfigInterpolator of(Function<String, @Nullable String> lookup, boolean failOnMissing) {
        return new ConfigInterpolator(Objects.requireNonNull(lookup, "lookup"), failOnMissing);
    }

    public boolean isEnabled() { return lookup != null; }

    /** Returns {@code true} when interpolation results depend only on process-immutable OS env or are disabled. */
    boolean isCacheStable() { return this == DISABLED || this == ENV; }

    /** Recursively interpolates all string scalars inside {@code root}, returning a fresh map. */
    public Map<String, Object> interpolateMap(
            Map<String, Object> root,
            Map<String, SourceSpan> spans,
            @Nullable SourceSpan docSpan,
            @Nullable ConfigDiagnostics diagnostics
    ) {
        if (lookup == null || root.isEmpty()) return root;
        return walkMap("", root, "<unknown>", Object2LongMaps.emptyMap(), spans, docSpan, diagnostics, null);
    }

    Map<String, Object> interpolateMapPacked(
            Map<String, Object> root,
            String sourceName,
            Object2LongMap<String> packedSpans,
            @Nullable SourceSpan docSpan,
            @Nullable ConfigDiagnostics diagnostics,
            boolean @Nullable [] touchedFlag
    ) {
        if (lookup == null || root.isEmpty()) return root;
        return walkMap("", root, sourceName, packedSpans, Map.of(), docSpan, diagnostics, touchedFlag);
    }

    /** Interpolates a single string expression (useful for targeted checks and tests). */
    public String interpolateString(String input, @Nullable SourceSpan span, String path, @Nullable ConfigDiagnostics diagnostics) {
        if (lookup == null || input.indexOf('$') < 0) return input;
        return resolveText(input, span, path, diagnostics, 0);
    }

    private Map<String, Object> walkMap(
            String prefix, Map<?, ?> source, String sourceName, Object2LongMap<String> packedSpans,
            Map<String, SourceSpan> spans, @Nullable SourceSpan docSpan, @Nullable ConfigDiagnostics diagnostics,
            boolean @Nullable [] touchedFlag
    ) {
        Map<String, Object> out = new LinkedHashMap<>(source.size());
        for (var entry : source.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            String key = entry.getKey().toString();
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            out.put(key, walkValue(path, entry.getValue(), sourceName, packedSpans, spans, docSpan, diagnostics, touchedFlag));
        }
        return out;
    }

    private Object walkValue(
            String path, Object value, String sourceName, Object2LongMap<String> packedSpans,
            Map<String, SourceSpan> spans, @Nullable SourceSpan docSpan, @Nullable ConfigDiagnostics diagnostics,
            boolean @Nullable [] touchedFlag
    ) {
        if (value instanceof String str) {
            if (str.indexOf('$') < 0) return str;
            if (touchedFlag != null) touchedFlag[0] = true;
            SourceSpan span = resolveSpan(path, sourceName, packedSpans, spans, docSpan);
            return resolveText(str, span, path, diagnostics, 0);
        }
        if (value instanceof Map<?, ?> map) {
            return walkMap(path, map, sourceName, packedSpans, spans, docSpan, diagnostics, touchedFlag);
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (int i = 0, n = list.size(); i < n; i++) {
                Object elem = list.get(i);
                out.add(elem == null ? null : walkValue(path + "[" + i + "]", elem, sourceName, packedSpans, spans, docSpan, diagnostics, touchedFlag));
            }
            return out;
        }
        return value;
    }

    private static @Nullable SourceSpan resolveSpan(
            String path, String sourceName, Object2LongMap<String> packedSpans,
            Map<String, SourceSpan> spans, @Nullable SourceSpan docSpan
    ) {
        long packed = packedSpans.getLong(path);
        if (packed != 0L) return YamlSection.unpackSpan(sourceName, packed);
        SourceSpan explicit = spans.get(path);
        return explicit != null ? explicit : docSpan;
    }

    private String resolveText(
            String input, @Nullable SourceSpan span, String path, @Nullable ConfigDiagnostics diagnostics, int depth
    ) {
        if (depth > MAX_DEPTH) {
            reportError(span, path, "Interpolation exceeded max nesting depth (" + MAX_DEPTH + ")", diagnostics);
            return input;
        }
        StringBuilder out = new StringBuilder(input.length());
        int i = 0, len = input.length();
        while (i < len) {
            if (input.charAt(i) == '$' && i + 2 < len && input.charAt(i + 1) == '$' && input.charAt(i + 2) == '{') {
                out.append("${");
                i += 3;
                continue;
            }
            if (input.charAt(i) == '$' && i + 1 < len && input.charAt(i + 1) == '{') {
                int close = findMatchingBrace(input, i + 2);
                if (close < 0) {
                    out.append(input.substring(i));
                    break;
                }
                out.append(evaluatePlaceholder(input.substring(i + 2, close), span, path, diagnostics, depth));
                i = close + 1;
                continue;
            }
            out.append(input.charAt(i++));
        }
        return out.toString();
    }

    private String evaluatePlaceholder(
            String expr, @Nullable SourceSpan span, String path, @Nullable ConfigDiagnostics diagnostics, int depth
    ) {
        int colon = findTopLevelColon(expr);
        String varName = (colon >= 0 ? expr.substring(0, colon) : expr).strip();
        String fallback = colon >= 0 ? expr.substring(colon + 1) : null;
        if (varName.isEmpty()) {
            reportError(span, path, "Empty interpolation variable '${" + expr + "}'", diagnostics);
            return "";
        }
        String resolved = lookup != null ? lookup.apply(varName) : null;
        if (resolved != null) {
            return resolved;
        }
        if (fallback != null) {
            return resolveText(fallback, span, path, diagnostics, depth + 1);
        }
        if (failOnMissing) {
            reportError(span, path, "Unresolved environment variable '${" + varName + "}' (provide a value or ':${var:default}')", diagnostics);
            return "";
        }
        return "${" + expr + "}";
    }

    private static int findMatchingBrace(String text, int from) {
        int depth = 1;
        for (int i = from, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if (c == '$' && i + 1 < n && text.charAt(i + 1) == '{') { depth++; i++; }
            else if (c == '}') { if (--depth == 0) return i; }
        }
        return -1;
    }

    private static int findTopLevelColon(String expr) {
        int depth = 0;
        for (int i = 0, n = expr.length(); i < n; i++) {
            char c = expr.charAt(i);
            if (c == '$' && i + 1 < n && expr.charAt(i + 1) == '{') { depth++; i++; }
            else if (c == '}' && depth > 0) depth--;
            else if (c == ':' && depth == 0) return i;
        }
        return -1;
    }

    private static void reportError(
            @Nullable SourceSpan span, String path, String message, @Nullable ConfigDiagnostics diagnostics
    ) {
        if (diagnostics != null) {
            diagnostics.error(span, path, message);
        } else {
            String prefix = span != null ? span.format() + " " : "";
            String p = path.isEmpty() ? "" : "(" + path + "): ";
            throw new IllegalArgumentException(prefix + p + message);
        }
    }
}
