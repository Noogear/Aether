package com.aether.core.config;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Typed immutable view over a {@link YamlSection} value preserving exact 1-based {@link SourceSpan}
 * coordinates and dot/index paths across scalars, sequences, and nested mappings.
 */
public sealed interface YamlNode permits YamlNode.Scalar, YamlNode.Seq, YamlNode.Mapping {

    SourceSpan span();

    String path();

    Object rawValue();

    /** Scalar YAML leaf node (string, number, or boolean). */
    record Scalar(Object value, SourceSpan span, String path) implements YamlNode {
        public Scalar {
            Objects.requireNonNull(value, "value");
            Objects.requireNonNull(span, "span");
            Objects.requireNonNull(path, "path");
        }

        public String asString() { return value.toString(); }

        @Override
        public Object rawValue() { return value; }
    }

    /** Sequence YAML node wrapping ordered child {@link YamlNode} elements with indexed spans. */
    record Seq(List<YamlNode> elements, SourceSpan span, String path) implements YamlNode {
        public Seq {
            elements = List.copyOf(Objects.requireNonNull(elements, "elements"));
            Objects.requireNonNull(span, "span");
            Objects.requireNonNull(path, "path");
        }

        public boolean isEmpty() { return elements.isEmpty(); }
        public int size() { return elements.size(); }
        public YamlNode get(int index) { return elements.get(index); }

        @Override
        public Object rawValue() {
            List<Object> out = new ArrayList<>(elements.size());
            for (int i = 0, n = elements.size(); i < n; i++) out.add(elements.get(i).rawValue());
            return List.copyOf(out);
        }
    }

    /** Mapping YAML node backed directly by a {@link YamlSection}. */
    record Mapping(YamlSection section, SourceSpan span, String path) implements YamlNode {
        public Mapping {
            Objects.requireNonNull(section, "section");
            Objects.requireNonNull(span, "span");
            Objects.requireNonNull(path, "path");
        }

        public boolean isEmpty() { return section.isEmpty(); }
        public Set<String> keys() { return section.keys(); }
        public boolean contains(String key) { return section.rawMap().containsKey(Objects.requireNonNull(key, "key")); }
        public SourceSpan spanOf(String relativePath) { return section.spanOf(relativePath); }
        public String fullPath(String relativePath) { return section.fullPath(relativePath); }

        public @Nullable YamlNode child(String key) {
            Object raw = section.rawMap().get(Objects.requireNonNull(key, "key"));
            return raw != null ? fromValue(section, key, raw) : null;
        }

        /** Resolves a direct child adaptively (ignoring {@code '-'}, {@code '_'}, whitespace, and ASCII case). */
        public @Nullable YamlNode childAdaptive(String key) {
            String rawKey = YamlKeyOps.findRawKey(section, Objects.requireNonNull(key, "key"));
            return rawKey != null ? child(rawKey) : null;
        }

        /** Returns {@code true} if any direct key matches {@code key} adaptively. */
        public boolean containsAdaptive(String key) {
            return YamlKeyOps.findRawKey(section, Objects.requireNonNull(key, "key")) != null;
        }

        /** Indexes direct keys by normalized identifier, reporting duplicate conflicts into {@code diagnostics}. */
        public Map<String, String> indexAdaptiveKeys(@Nullable ConfigDiagnostics diagnostics) {
            return YamlKeyOps.indexKeys(section, diagnostics);
        }

        /** Creates an adaptive, key-tracking {@link YamlFieldReader} indexing direct keys once. */
        public YamlFieldReader reader(ConfigDiagnostics diagnostics) {
            return YamlFieldReader.of(this, diagnostics);
        }

        /**
         * Reads this mapping via a tracked {@link YamlFieldReader} and automatically emits unknown-key
         * warnings once {@code decoder} returns (unless already checked explicitly).
         */
        public <T> @Nullable T read(ConfigDiagnostics diagnostics, Function<YamlFieldReader, @Nullable T> decoder) {
            Objects.requireNonNull(decoder, "decoder");
            YamlFieldReader reader = reader(diagnostics);
            T result = decoder.apply(reader);
            reader.warnUnknownKeys();
            return result;
        }

        /** Recursively overlays {@code override} onto this mapping while preserving source spans. */
        public Mapping overlay(Mapping override) {
            Objects.requireNonNull(override, "override");
            return ofSection(YamlKeyOps.overlay(section, override.section()));
        }

        public Map<String, YamlNode> entries() {
            Map<String, Object> raw = section.rawMap();
            if (raw.isEmpty()) return Map.of();
            Map<String, YamlNode> out = new LinkedHashMap<>(raw.size());
            for (var entry : raw.entrySet()) {
                out.put(entry.getKey(), fromValue(section, entry.getKey(), entry.getValue()));
            }
            return Collections.unmodifiableMap(out);
        }

        @Override
        public Object rawValue() { return section.rawMap(); }
    }

    static Mapping ofSection(YamlSection section) {
        Objects.requireNonNull(section, "section");
        return new Mapping(section, section.spanOf(""), section.pathPrefix());
    }

    static YamlNode fromValue(YamlSection owner, String relativePath, Object raw) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(relativePath, "relativePath");
        Objects.requireNonNull(raw, "raw");
        SourceSpan span = owner.spanOf(relativePath);
        String fullPath = owner.fullPath(relativePath);
        if (raw instanceof Map<?, ?> map) {
            return new Mapping(owner.wrapChildMap(relativePath, map), span, fullPath);
        }
        if (raw instanceof List<?> list) {
            return buildSeq(owner, relativePath, list, span, fullPath);
        }
        return new Scalar(raw, span, fullPath);
    }

    private static Seq buildSeq(
            YamlSection owner, String relativePath, List<?> list, SourceSpan span, String fullPath
    ) {
        if (list.isEmpty()) return new Seq(List.of(), span, fullPath);
        List<YamlNode> elems = new ArrayList<>(list.size());
        for (int i = 0, n = list.size(); i < n; i++) {
            Object elem = list.get(i);
            if (elem != null) elems.add(fromValue(owner, relativePath + "[" + i + "]", elem));
        }
        return new Seq(elems, span, fullPath);
    }
}
