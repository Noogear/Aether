package com.aether.core.config;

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
 * Immutable, zero-reflection YAML section view backed by Paper's bundled SnakeYAML 2.2 with dot-path navigation.
 */
public final class YamlSection {

    public static final YamlSection EMPTY = new YamlSection(Map.of());

    private final Map<String, Object> raw;

    YamlSection(Map<String, Object> raw) {
        this.raw = Collections.unmodifiableMap(raw);
    }

    public boolean isEmpty() {
        return raw.isEmpty();
    }

    public Set<String> keys() {
        return raw.keySet();
    }

    public boolean contains(String path) {
        return resolve(path) != null;
    }

    public YamlSection section(String path) {
        Object value = resolve(path);
        if (value instanceof Map<?, ?> map) {
            return new YamlSection(normalizeMap(map));
        }
        return EMPTY;
    }

    public Map<String, YamlSection> sections(String path) {
        YamlSection parent = path.isEmpty() ? this : section(path);
        if (parent.isEmpty()) {
            return Map.of();
        }
        Map<String, YamlSection> out = new LinkedHashMap<>();
        for (var entry : parent.raw.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> child) {
                out.put(entry.getKey(), new YamlSection(normalizeMap(child)));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    public String string(String path, String defaultValue) {
        Object value = resolve(path);
        return value != null ? value.toString() : defaultValue;
    }

    public String requireString(String path) {
        Object value = resolve(path);
        if (value == null || value.toString().isBlank()) {
            throw new IllegalArgumentException("Missing required config string at '" + path + "'");
        }
        return value.toString();
    }

    /** Parses an Adventure {@link Key} (defaults to {@code minecraft:} if no namespace is present). */
    public @Nullable Key keyValue(String path, @Nullable Key defaultValue) {
        Object value = resolve(path);
        if (value == null) {
            return defaultValue;
        }
        String raw = value.toString().strip();
        return raw.isEmpty() ? defaultValue : Key.key(raw);
    }

    public int intValue(String path, int defaultValue) {
        Number num = numberOrNull(resolve(path));
        return num != null ? num.intValue() : defaultValue;
    }

    public long longValue(String path, long defaultValue) {
        Number num = numberOrNull(resolve(path));
        return num != null ? num.longValue() : defaultValue;
    }

    public double doubleValue(String path, double defaultValue) {
        Number num = numberOrNull(resolve(path));
        return num != null ? num.doubleValue() : defaultValue;
    }

    public boolean boolValue(String path, boolean defaultValue) {
        Object value = resolve(path);
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof String str) {
            return Boolean.parseBoolean(str.strip());
        }
        return defaultValue;
    }

    public List<String> stringList(String path) {
        Object value = resolve(path);
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null) {
                out.add(item.toString());
            }
        }
        return List.copyOf(out);
    }

    /** Flattens nested string/scalar leaves into dot-separated keys (ideal for lang/message catalogs). */
    public Map<String, String> flattenStrings() {
        Map<String, String> out = new LinkedHashMap<>();
        flattenInto("", raw, out);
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
        if (path.isEmpty()) {
            return raw;
        }
        Object direct = raw.get(path);
        if (direct != null) {
            return direct;
        }
        return walkPath(raw, path);
    }

    private static @Nullable Object walkPath(Map<?, ?> root, String path) {
        Object current = root;
        int start = 0;
        int len = path.length();
        while (start <= len) {
            int dot = path.indexOf('.', start);
            String segment = dot < 0 ? path.substring(start) : path.substring(start, dot);
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(segment);
            if (current == null || dot < 0) {
                return current;
            }
            start = dot + 1;
        }
        return current;
    }

    private static @Nullable Number numberOrNull(@Nullable Object value) {
        if (value instanceof Number num) {
            return num;
        }
        if (value instanceof String str) {
            String trimmed = str.strip();
            if (trimmed.isEmpty()) return null;
            return trimmed.indexOf('.') >= 0 ? Double.parseDouble(trimmed) : Long.parseLong(trimmed);
        }
        return null;
    }

    private static void flattenInto(String prefix, Map<?, ?> map, Map<String, String> out) {
        for (var entry : map.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            String key = prefix.isEmpty() ? entry.getKey().toString() : prefix + "." + entry.getKey();
            Object val = entry.getValue();
            if (val instanceof Map<?, ?> nested) {
                flattenInto(key, nested, out);
            } else if (val instanceof List<?> list) {
                out.put(key, joinList(list));
            } else {
                out.put(key, val.toString());
            }
        }
    }

    private static String joinList(List<?> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append('\n');
            Object item = list.get(i);
            if (item != null) sb.append(item);
        }
        return sb.toString();
    }
}
