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
    final class Scalar implements YamlNode {
        private final Object value;
        private final SourceSpan span;
        private final String path;

        public Scalar(Object value, SourceSpan span, String path) {
            this(
                    true,
                    Objects.requireNonNull(value, "value"),
                    Objects.requireNonNull(span, "span"),
                    Objects.requireNonNull(path, "path")
            );
        }

        private Scalar(boolean trusted, Object value, SourceSpan span, String path) {
            this.value = value;
            this.span = span;
            this.path = path;
        }

        static Scalar trusted(Object value, SourceSpan span, String path) {
            return new Scalar(true, value, span, path);
        }

        public Object value() { return value; }
        @Override public SourceSpan span() { return span; }
        @Override public String path() { return path; }
        public String asString() { return value.toString(); }
        @Override public Object rawValue() { return value; }

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof Scalar other
                    && value.equals(other.value)
                    && span.equals(other.span)
                    && path.equals(other.path);
        }

        @Override
        public int hashCode() { return Objects.hash(value, span, path); }

        @Override
        public String toString() { return "Scalar[value=" + value + ", span=" + span + ", path=" + path + "]"; }
    }

    /** Sequence YAML node wrapping ordered child {@link YamlNode} elements with indexed spans. */
    final class Seq implements YamlNode {
        private final List<YamlNode> elements;
        private final SourceSpan span;
        private final String path;

        public Seq(List<YamlNode> elements, SourceSpan span, String path) {
            this(
                    true,
                    List.copyOf(Objects.requireNonNull(elements, "elements")),
                    Objects.requireNonNull(span, "span"),
                    Objects.requireNonNull(path, "path")
            );
        }

        private Seq(boolean trusted, List<YamlNode> elements, SourceSpan span, String path) {
            this.elements = elements;
            this.span = span;
            this.path = path;
        }

        static Seq trusted(List<YamlNode> unmodifiableElements, SourceSpan span, String path) {
            return new Seq(true, unmodifiableElements, span, path);
        }

        public List<YamlNode> elements() { return elements; }
        @Override public SourceSpan span() { return span; }
        @Override public String path() { return path; }
        public boolean isEmpty() { return elements.isEmpty(); }
        public int size() { return elements.size(); }
        public YamlNode get(int index) { return elements.get(index); }

        @Override
        public Object rawValue() {
            if (elements.isEmpty()) return List.of();
            List<Object> out = new ArrayList<>(elements.size());
            for (int i = 0, n = elements.size(); i < n; i++) out.add(elements.get(i).rawValue());
            return Collections.unmodifiableList(out);
        }

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof Seq other
                    && elements.equals(other.elements)
                    && span.equals(other.span)
                    && path.equals(other.path);
        }

        @Override
        public int hashCode() { return Objects.hash(elements, span, path); }

        @Override
        public String toString() { return "Seq[elements=" + elements + ", span=" + span + ", path=" + path + "]"; }
    }

    /** Mapping YAML node backed directly by a {@link YamlSection}. */
    final class Mapping implements YamlNode {
        private final YamlSection section;
        private final SourceSpan span;
        private final String path;

        public Mapping(YamlSection section, SourceSpan span, String path) {
            this(
                    true,
                    Objects.requireNonNull(section, "section"),
                    Objects.requireNonNull(span, "span"),
                    Objects.requireNonNull(path, "path")
            );
        }

        private Mapping(boolean trusted, YamlSection section, SourceSpan span, String path) {
            this.section = section;
            this.span = span;
            this.path = path;
        }

        static Mapping trusted(YamlSection section, SourceSpan span, String path) {
            return new Mapping(true, section, span, path);
        }

        public YamlSection section() { return section; }
        @Override public SourceSpan span() { return span; }
        @Override public String path() { return path; }
        public boolean isEmpty() { return section.isEmpty(); }
        public Set<String> keys() { return section.keys(); }
        public boolean contains(String key) { return section.rawMap().containsKey(Objects.requireNonNull(key, "key")); }
        public SourceSpan spanOf(String relativePath) { return section.spanOf(relativePath); }
        public String fullPath(String relativePath) { return section.fullPath(relativePath); }

        public @Nullable YamlNode child(String key) {
            return childTrusted(Objects.requireNonNull(key, "key"));
        }

        @Nullable YamlNode childTrusted(String key) {
            Object raw = section.rawMap().get(key);
            return raw != null ? fromValue(section, key, raw) : null;
        }

        /** Reports every key outside an exact, case-sensitive schema as an error. */
        void rejectUnknownKeys(Set<String> allowed, ConfigDiagnostics diagnostics) {
            for (String key : keys()) {
                if (!allowed.contains(key)) {
                    diagnostics.error(spanOf(key), fullPath(key), "Unknown key '" + key + "'");
                }
            }
        }

        /** Resolves a direct child adaptively (ignoring {@code '-'}, {@code '_'}, whitespace, and ASCII case). */
        public @Nullable YamlNode childAdaptive(String key) {
            String rawKey = YamlKeyOps.findRawKey(section, Objects.requireNonNull(key, "key"));
            return rawKey != null ? childTrusted(rawKey) : null;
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

        @Override
        public boolean equals(@Nullable Object obj) {
            return obj instanceof Mapping other
                    && section.equals(other.section)
                    && span.equals(other.span)
                    && path.equals(other.path);
        }

        @Override
        public int hashCode() { return Objects.hash(section, span, path); }

        @Override
        public String toString() { return "Mapping[section=" + section + ", span=" + span + ", path=" + path + "]"; }
    }

    static Mapping ofSection(YamlSection section) {
        String prefix = section.pathPrefix();
        return Mapping.trusted(section, section.spanForFullPath(prefix), prefix);
    }

    static YamlNode fromValue(YamlSection owner, String relativePath, Object raw) {
        String fullPath = owner.fullPathTrusted(relativePath);
        SourceSpan span = owner.spanForFullPath(fullPath);
        if (raw instanceof Map<?, ?> map) {
            return Mapping.trusted(owner.wrapChildMapAtFullPath(fullPath, map), span, fullPath);
        }
        if (raw instanceof List<?> list) {
            return buildSeq(owner, relativePath, list, span, fullPath);
        }
        return Scalar.trusted(raw, span, fullPath);
    }

    private static Seq buildSeq(
            YamlSection owner, String relativePath, List<?> list, SourceSpan span, String fullPath
    ) {
        if (list.isEmpty()) return Seq.trusted(List.of(), span, fullPath);
        List<YamlNode> elems = new ArrayList<>(list.size());
        for (int i = 0, n = list.size(); i < n; i++) {
            Object elem = list.get(i);
            if (elem != null) elems.add(fromValue(owner, relativePath + "[" + i + "]", elem));
        }
        return Seq.trusted(elems.isEmpty() ? List.of() : Collections.unmodifiableList(elems), span, fullPath);
    }
}
