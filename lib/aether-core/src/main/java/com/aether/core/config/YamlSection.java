package com.aether.core.config;

import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import net.kyori.adventure.key.Key;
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
        this.raw = Collections.unmodifiableMap(raw);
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

    YamlSection wrapChildMap(String relativePath, Map<?, ?> map) {
        return new YamlSection(normalizeMap(map), sourceName, fullPath(relativePath), packedSpans, interpolated);
    }

    YamlSection withoutKey(String key) {
        if (!raw.containsKey(key)) return this;
        Map<String, Object> copy = new LinkedHashMap<>(raw);
        copy.remove(key);
        return new YamlSection(copy, sourceName, pathPrefix, packedSpans, interpolated);
    }

    /** Combines this section's prefix with {@code relativePath} for full diagnostic reporting. */
    public String fullPath(String relativePath) {
        Objects.requireNonNull(relativePath, "relativePath");
        if (relativePath.isEmpty()) return pathPrefix;
        return pathPrefix.isEmpty() ? relativePath : pathPrefix + "." + relativePath;
    }

    /** Returns the 1-based {@link SourceSpan} of {@code relativePath}, unpacking lazily on demand. */
    public SourceSpan spanOf(String relativePath) {
        String full = fullPath(relativePath);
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
        if (value instanceof Map<?, ?> map) {
            return new YamlSection(normalizeMap(map), sourceName, fullPath(path), packedSpans, interpolated);
        }
        return new YamlSection(Map.of(), sourceName, fullPath(path), packedSpans, interpolated);
    }

    public Map<String, YamlSection> sections(String path) {
        YamlSection parent = path.isEmpty() ? this : section(path);
        if (parent.isEmpty()) return Map.of();
        Map<String, YamlSection> out = new LinkedHashMap<>();
        for (var entry : parent.raw.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> child) {
                out.put(entry.getKey(), new YamlSection(
                        normalizeMap(child), sourceName, parent.fullPath(entry.getKey()), packedSpans, interpolated
                ));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    /** Returns every mapping element inside a YAML sequence at {@code path} with indexed diagnostic paths. */
    public List<YamlSection> sectionList(String path) {
        Object value = resolve(path);
        if (!(value instanceof List<?> list) || list.isEmpty()) return List.of();
        String base = fullPath(path);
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

    public String requireString(String path) {
        Object value = resolve(path);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException(spanOf(path).format()
                    + " (" + fullPath(path) + "): Missing required config string");
        }
        return value.toString();
    }

    /** Parses an Adventure {@link Key} (defaults to {@code minecraft:} if no namespace is present). */
    public @Nullable Key keyValue(String path, @Nullable Key defaultValue) {
        Object value = resolve(path);
        if (value == null) return defaultValue;
        String rawText = value.toString().strip();
        return rawText.isEmpty() ? defaultValue : Key.key(rawText);
    }

    public int intValue(String path, int def) { Number n = numberOrNull(resolve(path)); return n != null ? n.intValue() : def; }
    public long longValue(String path, long def) { Number n = numberOrNull(resolve(path)); return n != null ? n.longValue() : def; }
    public double doubleValue(String path, double def) { Number n = numberOrNull(resolve(path)); return n != null ? n.doubleValue() : def; }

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

    int strictInt(String path) {
        long val = strictLong(path);
        if (val < Integer.MIN_VALUE || val > Integer.MAX_VALUE) throw new NumberFormatException("Out of int range: " + val);
        return (int) val;
    }

    long strictLong(String path) {
        Object value = resolve(path);
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return ((Number) value).longValue();
        }
        if (value instanceof String str && !str.isBlank()) return Long.parseLong(str.strip());
        throw new NumberFormatException(String.valueOf(value));
    }

    double strictDouble(String path) {
        Object value = resolve(path);
        if (value instanceof Number num) return num.doubleValue();
        if (value instanceof String str && !str.isBlank()) return Double.parseDouble(str.strip());
        throw new NumberFormatException(String.valueOf(value));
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
