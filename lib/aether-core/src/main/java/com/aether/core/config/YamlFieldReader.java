package com.aether.core.config;

import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Stateful adaptive-key reader for a single {@link YamlNode.Mapping} that indexes direct keys once,
 * reports duplicate normalized key conflicts, tracks every queried canonical key automatically, and
 * emits typo-aware unknown-key warnings or exposes unconsumed entries for open-schema mappings.
 */
public final class YamlFieldReader {

    private final YamlNode.Mapping mapping;
    private final ConfigDiagnostics diagnostics;
    private final int errorsBefore;
    private final Map<String, String> keyIndex;
    private final Set<String> declaredKeys = new LinkedHashSet<>();
    private final Set<String> declaredNormalized = new HashSet<>();
    private boolean unknownChecked;

    private YamlFieldReader(YamlNode.Mapping mapping, ConfigDiagnostics diagnostics) {
        this.mapping = Objects.requireNonNull(mapping, "mapping");
        this.diagnostics = Objects.requireNonNull(diagnostics, "diagnostics");
        this.errorsBefore = diagnostics.errorCount();
        this.keyIndex = YamlKeyOps.indexKeys(mapping.section(), diagnostics);
    }

    /** Creates a reader over {@code mapping}, indexing adaptive keys once and reporting duplicate conflicts. */
    public static YamlFieldReader of(YamlNode.Mapping mapping, ConfigDiagnostics diagnostics) {
        return new YamlFieldReader(mapping, diagnostics);
    }

    public YamlNode.Mapping mapping() { return mapping; }
    public ConfigDiagnostics diagnostics() { return diagnostics; }
    public Set<String> declaredKeys() { return Collections.unmodifiableSet(declaredKeys); }

    /** Returns {@code true} if any error (including duplicate key conflicts) occurred since opening this reader. */
    public boolean hasErrors() { return diagnostics.errorCount() > errorsBefore; }

    /** Records {@code key} as declared and returns {@code true} if present adaptively in the mapping. */
    public boolean has(String key) {
        return keyIndex.containsKey(recordKey(key));
    }

    /** Records {@code key} as declared and returns the actual raw YAML key if present, else {@code null}. */
    public @Nullable String rawKey(String key) {
        return keyIndex.get(recordKey(key));
    }

    /** Records {@code key} as declared and returns the raw child {@link YamlNode} if present, else {@code null}. */
    public @Nullable YamlNode node(String key) {
        String raw = keyIndex.get(recordKey(key));
        return raw != null ? mapping.childTrusted(raw) : null;
    }

    /** Records {@code key}, decodes it via {@code codec} if present, or returns {@code fallback}. */
    public <T> T opt(String key, YamlCodec<T> codec, T fallback) {
        Objects.requireNonNull(codec, "codec");
        Objects.requireNonNull(fallback, "fallback");
        YamlNode child = node(key);
        if (child == null) return fallback;
        T decoded = codec.decode(child, diagnostics);
        return decoded != null ? decoded : fallback;
    }

    /** Records {@code key} and decodes it via {@code codec} if present, else returns {@code null}. */
    public <T> @Nullable T optNullable(String key, YamlCodec<T> codec) {
        Objects.requireNonNull(codec, "codec");
        YamlNode child = node(key);
        return child == null ? null : codec.decode(child, diagnostics);
    }

    /** Records {@code key}, emits a missing-field error if absent, or decodes it via {@code codec}. */
    public <T> @Nullable T req(String key, YamlCodec<T> codec) {
        Objects.requireNonNull(codec, "codec");
        YamlNode child = node(key);
        if (child == null) {
            diagnostics.error(mapping.span(), mapping.fullPath(key), "Missing required field '" + key + "'");
            return null;
        }
        return codec.decode(child, diagnostics);
    }

    /** Records {@code key} and returns it as a {@link YamlNode.Mapping} if present, emitting an error on wrong type. */
    public YamlNode.@Nullable Mapping optMapping(String key) {
        YamlNode child = node(key);
        if (child == null) return null;
        if (child instanceof YamlNode.Mapping m) return m;
        diagnostics.error(child.span(), child.path(), "Expected YAML mapping for '" + key + "'");
        return null;
    }

    /** Records {@code key} and returns it as a {@link YamlNode.Seq} if present, emitting an error on wrong type. */
    public YamlNode.@Nullable Seq optSeq(String key) {
        YamlNode child = node(key);
        if (child == null) return null;
        if (child instanceof YamlNode.Seq s) return s;
        diagnostics.error(child.span(), child.path(), "Expected YAML list for '" + key + "'");
        return null;
    }

    /** Validates the exact spelling of this reader's fields after all delegated reads have completed. */
    public void rejectUnknownKeys() {
        if (unknownChecked) throw new IllegalStateException("Mapping already validated: " + mapping.path());
        unknownChecked = true;
        mapping.rejectUnknownKeys(declaredKeys, diagnostics);
    }

    /** Explicitly registers canonical keys as allowed/consumed without decoding them. */
    public void allow(String... keys) {
        Objects.requireNonNull(keys, "keys");
        for (String key : keys) recordKey(key);
    }

    /** Explicitly registers a collection of canonical keys as allowed/consumed without decoding them. */
    public void allowAll(Collection<String> keys) {
        Objects.requireNonNull(keys, "keys");
        for (String key : keys) recordKey(key);
    }

    /**
     * Emits typo-aware warnings for direct keys not matching any recorded key (idempotent per reader).
     *
     * @return number of unknown keys reported by this call ({@code 0} if already checked)
     */
    public int warnUnknownKeys() {
        if (unknownChecked) return 0;
        unknownChecked = true;
        return YamlKeyOps.warnUnknownKeys(mapping.section(), keyIndex, declaredKeys, declaredNormalized, diagnostics);
    }

    /** Returns direct mapping entries whose normalized keys have not been queried or allowed yet. */
    public Map<String, YamlNode> unconsumedEntries() {
        if (keyIndex.isEmpty()) return Map.of();
        Map<String, YamlNode> out = null;
        for (var entry : keyIndex.entrySet()) {
            if (declaredNormalized.contains(entry.getKey())) continue;
            String rawKey = entry.getValue();
            YamlNode child = mapping.childTrusted(rawKey);
            if (child != null) {
                if (out == null) out = new LinkedHashMap<>();
                out.put(rawKey, child);
            }
        }
        return out == null ? Map.of() : Collections.unmodifiableMap(out);
    }

    private String recordKey(String key) {
        Objects.requireNonNull(key, "key");
        String norm = YamlKeyOps.normalize(key);
        if (declaredNormalized.add(norm)) declaredKeys.add(key);
        return norm;
    }
}
