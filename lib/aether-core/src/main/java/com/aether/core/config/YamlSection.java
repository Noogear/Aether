package com.aether.core.config;

import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable YAML section view backed by Paper's bundled SnakeYAML 2.2 with
 * dot-path navigation, list-of-sections traversal, and 1-based {@link SourceSpan} tracking.
 */
public final class YamlSection {

    public static final YamlSection EMPTY = new YamlSection(Map.of(), "<empty>", "", Object2LongMaps.emptyMap(), false);

    private final Map<String, Object> raw;
    private final String sourceName;
    private final String pathPrefix;
    private final Object2LongMap<String> packedSpans;
    private final boolean interpolated;

    YamlSection(Map<String, Object> raw, String sourceName, String pathPrefix,
            Object2LongMap<String> packedSpans, boolean interpolated) {
        this.raw = raw.isEmpty() ? Map.of() : Collections.unmodifiableMap(raw);
        this.sourceName = sourceName;
        this.pathPrefix = pathPrefix;
        this.packedSpans = packedSpans;
        this.interpolated = interpolated;
    }

    static YamlSection empty(String sourceName) {
        return new YamlSection(Map.of(), sourceName, "", Object2LongMaps.emptyMap(), false);
    }

    boolean wasInterpolated() { return interpolated; }
    Object2LongMap<String> packedSpans() { return packedSpans; }

    static long packSpan(int line, int column) {
        return (((long) line) << 32) | (column & 0xFFFFFFFFL);
    }

    static SourceSpan unpackSpan(String sourceName, long packed) {
        return new SourceSpan(sourceName, (int) (packed >>> 32), (int) packed);
    }

    /** Replaces a known scalar in an immutable section while preserving source spans. */
    public YamlSection withValue(String key, Object value) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        int dot = key.indexOf('.');
        String field = dot < 0 ? key : key.substring(0, dot);
        if (!raw.containsKey(field)) throw new IllegalArgumentException("Missing configuration key " + fullPathTrusted(key));
        var next = new LinkedHashMap<>(raw);
        Object copied = dot < 0 ? copy(value, fullPath(field), null, 0) : section(field).withValue(key.substring(dot + 1), value).rawMap();
        next.put(field, copied);
        return new YamlSection(next, sourceName, pathPrefix, packedSpans, interpolated);
    }

    /** Copies the supplied YAML data recursively, retaining the source and diagnostic prefix. */
    public YamlSection withEntries(Map<String, ?> entries) {
        return derive(Objects.requireNonNull(entries), null);
    }

    /** Replaces single-key scalar references and rewrites leaf text once, retaining diagnostic paths. */
    public YamlSection bindScalars(String refKey, Map<String, ?> bindings, java.util.function.UnaryOperator<String> text) {
        if (Objects.requireNonNull(refKey).isBlank()) throw new IllegalArgumentException("Empty scalar reference key");
        return derive(raw, new Expansion(refKey, Objects.requireNonNull(bindings), Objects.requireNonNull(text)));
    }

    private record Expansion(String key, Map<String, ?> values, java.util.function.UnaryOperator<String> text) {}

    private YamlSection derive(Map<String, ?> entries, @Nullable Expansion expansion) {
        var result = new LinkedHashMap<String, Object>();
        entries.forEach((key, value) -> result.put(Objects.requireNonNull(key),
                copy(value, fullPath(key), expansion, 0)));
        return new YamlSection(result, sourceName, pathPrefix, packedSpans, interpolated);
    }

    private Object copy(Object value, String path, @Nullable Expansion expansion, int depth) {
        if (depth > 32) throw invalid(path, "mapping depth exceeds 32");
        Objects.requireNonNull(value, path);
        if (value instanceof List<?> list) {
            var out = new java.util.ArrayList<>(list.size());
            for (int i = 0; i < list.size(); i++) out.add(copy(list.get(i), path + "[" + i + "]", expansion, depth + 1));
            return List.copyOf(out);
        }
        if (value instanceof Map<?, ?> map) return copyMap(map, path, expansion, depth);
        if (!isScalar(value)) throw invalid(path, "unsupported YAML scalar " + value.getClass().getName());
        return expansion != null && value instanceof String s ? Objects.requireNonNull(expansion.text.apply(s), path) : value;
    }

    private Object copyMap(Map<?, ?> map, String path, @Nullable Expansion expansion, int depth) {
        if (expansion != null && map.containsKey(expansion.key)) return reference(map, path, expansion);
        var out = new LinkedHashMap<String, Object>();
        for (var entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw invalid(path, "expected a string key");
            out.put(key, copy(entry.getValue(), path + "." + key, expansion, depth + 1));
        }
        return Collections.unmodifiableMap(out);
    }

    private Object reference(Map<?, ?> map, String path, Expansion expansion) {
        if (map.size() != 1 || !(map.get(expansion.key) instanceof String key) || key.isBlank()) {
            throw invalid(path, "expected only " + expansion.key + " with a string reference");
        }
        var resolved = expansion.values.get(key);
        if (!isScalar(resolved)) throw invalid(path, "undefined scalar reference " + key);
        return resolved;
    }

    private IllegalArgumentException invalid(String path, String problem) {
        return new IllegalArgumentException(spanForFullPath(path).format() + " " + path + " " + problem);
    }

    private static boolean isScalar(@Nullable Object value) {
        return value instanceof String || value instanceof Boolean || value instanceof Integer || value instanceof Long
                || value instanceof java.math.BigInteger || value instanceof Double d && Double.isFinite(d)
                || value instanceof Float f && Float.isFinite(f) || value instanceof Short || value instanceof Byte
                || value instanceof java.math.BigDecimal;
    }

    public boolean isEmpty() { return raw.isEmpty(); }
    public Set<String> keys() { return raw.keySet(); }
    public String sourceName() { return sourceName; }
    public String pathPrefix() { return pathPrefix; }
    public boolean contains(String path) { return resolve(path) != null; }
    /** Returns the raw SnakeYAML value at {@code path} (Map/List/scalar) for Codec decoding, or {@code null}. */
    public @Nullable Object rawValue(String path) { return resolve(path); }
    /** Returns the unmodifiable backing key-value map of this section. */
    public Map<String, Object> rawMap() { return raw; }
    /** Returns this section as a typed {@link YamlNode.Mapping} preserving exact source spans. */
    public YamlNode.Mapping asNode() { return YamlNode.ofSection(this); }
    /** Resolves {@code path} into a typed {@link YamlNode} view, or {@code null} when absent. */
    public @Nullable YamlNode node(String path) {
        Object value = resolve(path);
        return value != null ? YamlNode.fromValue(this, path, value) : null;
    }

    YamlSection wrapChildMapAtFullPath(String fullPath, Map<?, ?> map) {
        return new YamlSection(normalizeMap(map), sourceName, fullPath, packedSpans, interpolated);
    }

    YamlSection withoutKey(String key) {
        if (!raw.containsKey(key)) return this;
        Map<String, Object> copy = new LinkedHashMap<>(raw);
        copy.remove(key);
        return new YamlSection(copy, sourceName, pathPrefix, packedSpans, interpolated);
    }

    /** Combines this section's prefix with {@code relativePath} for full diagnostic reporting. */
    public String fullPath(String relativePath) {
        return fullPathTrusted(Objects.requireNonNull(relativePath, "relativePath"));
    }

    String fullPathTrusted(String relativePath) {
        if (relativePath.isEmpty()) return pathPrefix;
        return pathPrefix.isEmpty() ? relativePath : pathPrefix + "." + relativePath;
    }

    /** Returns the 1-based {@link SourceSpan} of {@code relativePath}, unpacking lazily on demand. */
    public SourceSpan spanOf(String relativePath) {
        return spanForFullPath(fullPath(relativePath));
    }

    SourceSpan spanForFullPath(String full) {
        long exact = packedSpans.getLong(full);
        if (exact != 0L) return unpackSpan(sourceName, exact);
        if (!pathPrefix.isEmpty()) {
            long parent = packedSpans.getLong(pathPrefix);
            if (parent != 0L) return unpackSpan(sourceName, parent);
        }
        return SourceSpan.ofSource(sourceName);
    }

    public YamlSection section(String path) {
        Object value = resolve(path);
        String full = fullPathTrusted(path);
        if (value instanceof Map<?, ?> map) {
            return new YamlSection(normalizeMap(map), sourceName, full, packedSpans, interpolated);
        }
        return new YamlSection(Map.of(), sourceName, full, packedSpans, interpolated);
    }

    /** Returns every mapping element inside a YAML sequence at {@code path} with indexed diagnostic paths. */
    public List<YamlSection> sectionList(String path) {
        Object value = resolve(path);
        if (!(value instanceof List<?> list) || list.isEmpty()) return List.of();
        String base = fullPathTrusted(path);
        List<YamlSection> out = new ArrayList<>(list.size());
        for (int i = 0, n = list.size(); i < n; i++) {
            if (list.get(i) instanceof Map<?, ?> map) {
                out.add(new YamlSection(normalizeMap(map), sourceName, base + "[" + i + "]", packedSpans, interpolated));
            }
        }
        return List.copyOf(out);
    }

    public String string(String path, String defaultValue) {
        Object value = resolve(path);
        return value != null ? value.toString() : defaultValue;
    }

    public int intValue(String path, int def) {
        Number n = numberOrNull(resolve(path));
        return n != null ? n.intValue() : def;
    }

    public long longValue(String path, long def) {
        Number n = numberOrNull(resolve(path));
        return n != null ? n.longValue() : def;
    }

    public double doubleValue(String path, double def) {
        Number n = numberOrNull(resolve(path));
        return n != null ? n.doubleValue() : def;
    }

    public boolean boolValue(String path, boolean defaultValue) {
        Object value = resolve(path);
        if (value instanceof Boolean bool) return bool;
        if (value instanceof String str) {
            String trimmed = str.strip();
            if ("true".equalsIgnoreCase(trimmed)) return true;
            if ("false".equalsIgnoreCase(trimmed)) return false;
        }
        return defaultValue;
    }

    public List<String> stringList(String path) {
        Object value = resolve(path);
        return (value instanceof List<?> list && !list.isEmpty()) ? toStringList(list) : List.of();
    }

    /** Flattens nested string/scalar leaves into dot-separated keys (ideal for lang/message catalogs). */
    public Map<String, String> flattenStrings() {
        Map<String, String> out = new LinkedHashMap<>();
        flattenInto("", raw, out);
        return Collections.unmodifiableMap(out);
    }

    /** Flattens YAML sequence leaves into dot-separated keys mapped to immutable string lists. */
    public Map<String, List<String>> flattenStringLists() {
        Map<String, List<String>> out = new LinkedHashMap<>();
        flattenListsInto("", raw, out);
        return Collections.unmodifiableMap(out);
    }

    static Map<String, Object> normalizeMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>(source.size());
        for (var entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                copy.put(entry.getKey().toString(), entry.getValue());
            }
        }
        return copy;
    }

    private @Nullable Object resolve(String path) {
        Objects.requireNonNull(path, "path");
        if (path.isEmpty()) return raw;
        Object direct = raw.get(path);
        if (direct != null) return direct;
        return walkPath(raw, path);
    }

    private static @Nullable Object walkPath(Map<?, ?> root, String path) {
        Object current = root;
        int start = 0;
        int len = path.length();
        while (start <= len) {
            int dot = path.indexOf('.', start);
            String segment = dot < 0 ? path.substring(start) : path.substring(start, dot);
            if (!(current instanceof Map<?, ?> map)) return null;
            current = map.get(segment);
            if (current == null || dot < 0) return current;
            start = dot + 1;
        }
        return current;
    }

    private static @Nullable Number numberOrNull(@Nullable Object value) {
        if (value instanceof Number num) return num;
        if (value instanceof String str) {
            String trimmed = str.strip();
            if (trimmed.isEmpty()) return null;
            try {
                boolean floating = trimmed.indexOf('.') >= 0 || trimmed.indexOf('e') >= 0 || trimmed.indexOf('E') >= 0;
                return floating ? Double.parseDouble(trimmed) : Long.parseLong(trimmed);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static void flattenInto(String prefix, Map<?, ?> map, Map<String, String> out) {
        for (var entry : map.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            String key = prefix.isEmpty() ? entry.getKey().toString() : prefix + "." + entry.getKey();
            Object val = entry.getValue();
            if (val instanceof Map<?, ?> nested) flattenInto(key, nested, out);
            else out.put(key, val instanceof List<?> list ? joinList(list) : val.toString());
        }
    }

    private static void flattenListsInto(String prefix, Map<?, ?> map, Map<String, List<String>> out) {
        for (var entry : map.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            String key = prefix.isEmpty() ? entry.getKey().toString() : prefix + "." + entry.getKey();
            Object val = entry.getValue();
            if (val instanceof Map<?, ?> nested) flattenListsInto(key, nested, out);
            else if (val instanceof List<?> list) out.put(key, toStringList(list));
        }
    }

    private static List<String> toStringList(List<?> list) {
        List<String> lines = new ArrayList<>(list.size());
        for (int i = 0, n = list.size(); i < n; i++) if (list.get(i) != null) lines.add(list.get(i).toString());
        return List.copyOf(lines);
    }

    private static String joinList(List<?> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0, n = list.size(); i < n; i++) {
            if (i > 0) sb.append('\n');
            if (list.get(i) != null) sb.append(list.get(i));
        }
        return sb.toString();
    }
}
