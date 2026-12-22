package com.aether.core.config;

import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Package-private adaptive identifier normalization (stripping {@code '-'}, {@code '_'}, and
 * whitespace while lowercasing ASCII) and span-preserving recursive YAML mapping overlay helpers.
 */
final class YamlKeyOps {

    private YamlKeyOps() {}

    /** Canonicalizes a schema key, enum token, or type ID by stripping {@code -}, {@code _}, and spaces and lowercasing ASCII. */
    static String normalize(String raw) {
        Objects.requireNonNull(raw, "raw");
        int len = raw.length();
        StringBuilder sb = null;
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == '-' || c == '_' || Character.isWhitespace(c)) {
                if (sb == null) {
                    sb = new StringBuilder(len);
                    sb.append(raw, 0, i);
                }
                continue;
            }
            char lowered = (c >= 'A' && c <= 'Z') ? (char) (c + ('a' - 'A')) : c;
            if (lowered != c && sb == null) {
                sb = new StringBuilder(len);
                sb.append(raw, 0, i);
            }
            if (sb != null) sb.append(lowered);
        }
        return sb == null ? raw : sb.toString();
    }

    /** Indexes direct keys of {@code section} by normalized identifier, reporting duplicate conflicts into {@code diag}. */
    static Map<String, String> indexKeys(YamlSection section, @Nullable ConfigDiagnostics diag) {
        Map<String, Object> raw = section.rawMap();
        if (raw.isEmpty()) return Map.of();
        Map<String, String> index = new LinkedHashMap<>(raw.size());
        for (String key : raw.keySet()) {
            String norm = normalize(key);
            String existing = index.putIfAbsent(norm, key);
            if (existing != null && !existing.equals(key) && diag != null) {
                diag.error(section, key, "Duplicate key '" + key + "' conflicts with '" + existing + "'");
            }
        }
        return index;
    }

    /** Resolves the actual raw key in {@code section} matching {@code targetKey} adaptively, or {@code null}. */
    static @Nullable String findRawKey(YamlSection section, String targetKey) {
        Map<String, Object> raw = section.rawMap();
        if (raw.containsKey(targetKey)) return targetKey;
        String targetNorm = normalize(targetKey);
        for (String key : raw.keySet()) {
            if (normalize(key).equals(targetNorm)) return key;
        }
        return null;
    }

    /** Emits warnings for direct keys not matching any canonical key in {@code allowedKeys} adaptively. */
    static int warnUnknownKeys(YamlSection section, Set<String> allowedKeys, ConfigDiagnostics diag) {
        Set<String> allowedNorm = new HashSet<>(allowedKeys.size());
        for (String allowed : allowedKeys) allowedNorm.add(normalize(allowed));
        int unknown = 0;
        for (String key : section.keys()) {
            if (allowedNorm.contains(normalize(key))) continue;
            unknown++;
            reportUnknownKey(section, key, allowedKeys, diag);
        }
        return unknown;
    }

    /** Emits warnings using pre-indexed adaptive keys and pre-normalized allowed keys. */
    static int warnUnknownKeys(
            YamlSection section, Map<String, String> keyIndex,
            Set<String> allowedKeys, Set<String> allowedNormalized, ConfigDiagnostics diag
    ) {
        int unknown = 0;
        for (var entry : keyIndex.entrySet()) {
            if (allowedNormalized.contains(entry.getKey())) continue;
            unknown++;
            reportUnknownKey(section, entry.getValue(), allowedKeys, diag);
        }
        return unknown;
    }

    private static void reportUnknownKey(
            YamlSection section, String rawKey, Set<String> allowedKeys, ConfigDiagnostics diag
    ) {
        String hint = ConfigDiagnostics.closestMatch(rawKey, allowedKeys);
        String msg = hint != null
                ? "Unknown key '" + rawKey + "'. Did you mean '" + hint + "'?"
                : "Unknown key '" + rawKey + "'";
        diag.warn(section, rawKey, msg);
    }

    private static final int MAX_MERGE_DEPTH = 64;

    /**
     * Recursively overlays {@code override} on top of {@code base}, matching nested mapping keys
     * adaptively with structural sharing for unmodified subtrees, bounded depth protection, and
     * 1-based {@link SourceSpan} preservation from both sources.
     */
    static YamlSection overlay(YamlSection base, YamlSection override) {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(override, "override");
        if (base.isEmpty()) return override;
        if (override.isEmpty()) return base;
        List<String[]> renamedPrefixes = new ArrayList<>(0);
        Map<String, Object> merged = mergeMaps(base.rawMap(), override.rawMap(), 0, "", renamedPrefixes);
        String targetPrefix = override.pathPrefix();
        Object2LongMap<String> mergedSpans = mergeSpans(base, override, targetPrefix, renamedPrefixes);
        return new YamlSection(merged, override.sourceName(), targetPrefix, mergedSpans,
                base.wasInterpolated() || override.wasInterpolated());
    }

    private static Map<String, Object> mergeMaps(
            Map<String, Object> base, Map<String, Object> override, int depth,
            String relPrefix, List<String[]> renamedPrefixes
    ) {
        if (base.isEmpty()) return override;
        if (override.isEmpty()) return base;
        if (depth >= MAX_MERGE_DEPTH) {
            throw new IllegalArgumentException("YAML deepMerge exceeded max nesting depth " + MAX_MERGE_DEPTH);
        }
        Map<String, Object> out = new LinkedHashMap<>(base.size() + override.size());
        out.putAll(base);
        Map<String, String> normToBaseKey = new LinkedHashMap<>(base.size());
        for (String k : base.keySet()) normToBaseKey.put(normalize(k), k);
        for (var entry : override.entrySet()) {
            String overKey = entry.getKey();
            Object overVal = entry.getValue();
            String childPrefix = relPrefix.isEmpty() ? overKey : relPrefix + "." + overKey;
            String existingKey = normToBaseKey.get(normalize(overKey));
            if (existingKey != null && !existingKey.equals(overKey)) {
                String oldPrefix = relPrefix.isEmpty() ? existingKey : relPrefix + "." + existingKey;
                renamedPrefixes.add(new String[]{oldPrefix, childPrefix});
                Object baseVal = out.remove(existingKey);
                out.put(overKey, mergeValue(baseVal, overVal, depth, childPrefix, renamedPrefixes));
                normToBaseKey.put(normalize(overKey), overKey);
            } else {
                out.put(overKey, mergeValue(out.get(overKey), overVal, depth, childPrefix, renamedPrefixes));
            }
        }
        return Collections.unmodifiableMap(out);
    }

    private static Object mergeValue(
            @Nullable Object baseVal, Object overVal, int depth,
            String childPrefix, List<String[]> renamedPrefixes
    ) {
        if (baseVal instanceof Map<?, ?> baseMap && overVal instanceof Map<?, ?> overMap) {
            return mergeMaps(
                    YamlSection.normalizeMap(baseMap), YamlSection.normalizeMap(overMap),
                    depth + 1, childPrefix, renamedPrefixes
            );
        }
        return overVal;
    }

    private static Object2LongMap<String> mergeSpans(
            YamlSection base, YamlSection override, String targetPrefix, List<String[]> renamedPrefixes
    ) {
        Object2LongOpenHashMap<String> out = new Object2LongOpenHashMap<>();
        String basePrefix = base.pathPrefix();
        for (var entry : base.packedSpans().object2LongEntrySet()) {
            String rel = relativeTo(entry.getKey(), basePrefix);
            if (rel != null) {
                rel = applyRenamedPrefixes(rel, renamedPrefixes);
                String remapped = targetPrefix.isEmpty() ? rel : (rel.isEmpty() ? targetPrefix : targetPrefix + "." + rel);
                out.put(remapped, entry.getLongValue());
            }
        }
        out.putAll(override.packedSpans());
        return Object2LongMaps.unmodifiable(out);
    }

    private static String applyRenamedPrefixes(String rel, List<String[]> renamedPrefixes) {
        if (renamedPrefixes.isEmpty() || rel.isEmpty()) return rel;
        String current = rel;
        for (int i = 0, n = renamedPrefixes.size(); i < n; i++) {
            String[] pair = renamedPrefixes.get(i);
            String oldPrefix = pair[0];
            if (current.equals(oldPrefix)) {
                current = pair[1];
            } else if (current.startsWith(oldPrefix + ".")) {
                current = pair[1] + current.substring(oldPrefix.length());
            }
        }
        return current;
    }

    private static @Nullable String relativeTo(String fullPath, String prefix) {
        if (prefix.isEmpty()) return fullPath;
        if (fullPath.equals(prefix)) return "";
        if (fullPath.startsWith(prefix + ".")) return fullPath.substring(prefix.length() + 1);
        return null;
    }
}
