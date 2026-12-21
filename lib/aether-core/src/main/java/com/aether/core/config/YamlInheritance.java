package com.aether.core.config;

import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Iterative, cycle-safe YAML template inheritance resolver and structural-sharing deep merger.
 * Supports single or multiple {@code extends} parents, {@code abstract: true} template filtering,
 * exact {@link SourceSpan} diagnostics with typo suggestions, and iterative DFS resolution.
 */
public final class YamlInheritance {

    public static final String DEFAULT_EXTENDS_KEY = "extends";
    public static final String DEFAULT_ABSTRACT_KEY = "abstract";
    private static final int MAX_MERGE_DEPTH = 64;

    private YamlInheritance() {}

    /**
     * Deep-merges {@code overlay} onto {@code base} using structural sharing for unmodified subtrees.
     * Nested maps merge recursively; lists and scalars in {@code overlay} replace those in {@code base}.
     */
    public static YamlSection deepMerge(YamlSection base, YamlSection overlay) {
        Objects.requireNonNull(base, "base");
        Objects.requireNonNull(overlay, "overlay");
        if (base.isEmpty()) return overlay;
        if (overlay.isEmpty()) return base;
        Map<String, Object> merged = deepMergeMaps(base.rawMap(), overlay.rawMap(), 0);
        return new YamlSection(merged, overlay.sourceName(), overlay.pathPrefix(),
                overlay.packedSpans(), base.wasInterpolated() || overlay.wasInterpolated());
    }

    /**
     * Collects entries across a multi-file pack (e.g. from {@link ConfigDirectoryHandle}), checks cross-file
     * duplicate IDs with exact {@link SourceSpan} diagnostics, and resolves cross-file template inheritance.
     *
     * @param fileSections map of file ID to parsed root {@link YamlSection}
     * @param rootKey optional wrapper section key (e.g. {@code "pets"}); {@code null} reads top-level keys
     * @param caseInsensitiveIds when {@code true}, lowercases collected entry IDs before duplicate &amp; inheritance checks
     * @param diagnostics optional diagnostics sink; fails fast when {@code null}
     */
    public static Map<String, YamlSection> resolvePack(
            Map<String, YamlSection> fileSections,
            @Nullable String rootKey,
            boolean caseInsensitiveIds,
            @Nullable ConfigDiagnostics diagnostics
    ) {
        Objects.requireNonNull(fileSections, "fileSections");
        if (fileSections.isEmpty()) return Map.of();
        ConfigDiagnostics targetDiag = diagnostics != null ? diagnostics : new ConfigDiagnostics();
        Map<String, YamlSection> collected = new LinkedHashMap<>();
        for (YamlSection fileSec : fileSections.values()) {
            YamlSection container = rootKey != null ? fileSec.section(rootKey) : fileSec;
            for (String rawId : container.keys()) {
                String id = caseInsensitiveIds ? rawId.strip().toLowerCase(Locale.ROOT) : rawId.strip();
                if (id.isEmpty()) continue;
                if (collected.containsKey(id)) {
                    targetDiag.error(container, rawId, "Duplicate entry ID '" + id + "' across config pack");
                    continue;
                }
                collected.put(id, container.section(rawId));
            }
        }
        Map<String, YamlSection> out = new Resolver(
                collected, DEFAULT_EXTENDS_KEY, DEFAULT_ABSTRACT_KEY, caseInsensitiveIds, targetDiag
        ).resolveAll();
        if (diagnostics == null) targetDiag.throwIfErrors("YamlInheritance");
        return out;
    }

    /** Resolves template inheritance using default {@code "extends"} and {@code "abstract"} directives. */
    public static Map<String, YamlSection> resolve(
            Map<String, YamlSection> entries, @Nullable ConfigDiagnostics diagnostics
    ) {
        return resolve(entries, DEFAULT_EXTENDS_KEY, DEFAULT_ABSTRACT_KEY, diagnostics);
    }

    /**
     * Resolves single/multi-parent inheritance across {@code entries}, stripping {@code extendsKey}
     * and {@code abstractKey} directives and excluding entries marked {@code abstract: true}.
     * When {@code diagnostics} is {@code null}, errors fail fast with {@link IllegalArgumentException}.
     */
    public static Map<String, YamlSection> resolve(
            Map<String, YamlSection> entries,
            String extendsKey,
            @Nullable String abstractKey,
            @Nullable ConfigDiagnostics diagnostics
    ) {
        Objects.requireNonNull(entries, "entries");
        Objects.requireNonNull(extendsKey, "extendsKey");
        if (entries.isEmpty()) return Map.of();
        ConfigDiagnostics targetDiag = diagnostics != null ? diagnostics : new ConfigDiagnostics();
        Resolver resolver = new Resolver(entries, extendsKey, abstractKey, false, targetDiag);
        Map<String, YamlSection> out = resolver.resolveAll();
        if (diagnostics == null) targetDiag.throwIfErrors("YamlInheritance");
        return out;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> deepMergeMaps(Map<String, Object> base, Map<String, Object> overlay, int depth) {
        if (base.isEmpty()) return overlay;
        if (overlay.isEmpty()) return base;
        if (depth >= MAX_MERGE_DEPTH) {
            throw new IllegalArgumentException("YAML deepMerge exceeded max nesting depth " + MAX_MERGE_DEPTH);
        }
        Map<String, Object> merged = new LinkedHashMap<>(base.size() + overlay.size());
        merged.putAll(base);
        for (var entry : overlay.entrySet()) {
            String key = entry.getKey();
            Object next = entry.getValue();
            Object prev = merged.get(key);
            if (prev instanceof Map<?, ?> prevMap && next instanceof Map<?, ?> nextMap) {
                merged.put(key, deepMergeMaps((Map<String, Object>) prevMap, (Map<String, Object>) nextMap, depth + 1));
            } else {
                merged.put(key, next);
            }
        }
        return Collections.unmodifiableMap(merged);
    }

    private static final class Resolver {
        private final Map<String, YamlSection> rawEntries;
        private final String extendsKey;
        private final @Nullable String abstractKey;
        private final boolean caseInsensitiveIds;
        private final ConfigDiagnostics diagnostics;
        private final Map<String, YamlSection> resolved;
        private final Set<String> failed = new HashSet<>();
        private final List<Frame> stack = new ArrayList<>();
        private final Map<String, Integer> activeIndex = new HashMap<>();

        Resolver(
                Map<String, YamlSection> rawEntries, String extendsKey,
                @Nullable String abstractKey, boolean caseInsensitiveIds, ConfigDiagnostics diagnostics
        ) {
            this.rawEntries = rawEntries;
            this.extendsKey = extendsKey;
            this.abstractKey = abstractKey;
            this.caseInsensitiveIds = caseInsensitiveIds;
            this.diagnostics = diagnostics;
            this.resolved = new HashMap<>(rawEntries.size());
        }

        Map<String, YamlSection> resolveAll() {
            Map<String, YamlSection> result = new LinkedHashMap<>(rawEntries.size());
            for (var entry : rawEntries.entrySet()) {
                String id = entry.getKey();
                if (!resolved.containsKey(id) && !failed.contains(id)) {
                    resolveIterative(id, entry.getValue());
                }
                YamlSection done = resolved.get(id);
                if (done != null && !isAbstract(entry.getValue())) {
                    result.put(id, done);
                }
            }
            return Collections.unmodifiableMap(result);
        }

        private void resolveIterative(String rootId, YamlSection rootSection) {
            pushFrame(rootId, rootSection);
            while (!stack.isEmpty()) {
                Frame frame = stack.getLast();
                if (frame.invalid || frame.nextParent >= frame.parents.size()) {
                    finishFrame(frame);
                } else {
                    stepParent(frame, frame.parents.get(frame.nextParent));
                }
            }
        }

        private void stepParent(Frame frame, String parentId) {
            YamlSection inherited = resolved.get(parentId);
            if (inherited != null) {
                frame.mergedMap = deepMergeMaps(frame.mergedMap, inherited.rawMap(), 0);
                frame.interpolated |= inherited.wasInterpolated();
                frame.nextParent++;
                return;
            }
            if (failed.contains(parentId)) {
                frame.invalid = true;
                return;
            }
            Integer cycleStart = activeIndex.get(parentId);
            if (cycleStart != null) {
                reportCycle(frame, parentId, cycleStart);
                frame.invalid = true;
                return;
            }
            YamlSection parentSection = rawEntries.get(parentId);
            if (parentSection == null) {
                reportMissingParent(frame, parentId);
                frame.invalid = true;
                return;
            }
            pushFrame(parentId, parentSection);
        }

        private void finishFrame(Frame frame) {
            stack.removeLast();
            activeIndex.remove(frame.id);
            if (frame.invalid) {
                failed.add(frame.id);
                return;
            }
            Map<String, Object> ownPayload = stripDirectives(frame.section.rawMap());
            Map<String, Object> finalMap = frame.mergedMap.isEmpty()
                    ? ownPayload
                    : deepMergeMaps(frame.mergedMap, ownPayload, 0);
            Object2LongMap<String> spans = frame.section.packedSpans();
            resolved.put(frame.id, new YamlSection(
                    finalMap, frame.section.sourceName(), frame.section.pathPrefix(),
                    spans != null ? spans : Object2LongMaps.emptyMap(),
                    frame.interpolated || frame.section.wasInterpolated()
            ));
        }

        private void pushFrame(String id, YamlSection section) {
            Frame frame = new Frame(id, section);
            Object directive = section.rawMap().get(extendsKey);
            if (directive != null) parseExtendsDirective(frame, directive);
            activeIndex.put(id, stack.size());
            stack.add(frame);
        }

        private void parseExtendsDirective(Frame frame, Object directive) {
            if (directive instanceof String single) addParentId(frame, single);
            else if (directive instanceof List<?> list) {
                for (int i = 0, n = list.size(); i < n; i++) {
                    if (list.get(i) instanceof String s) addParentId(frame, s);
                    else markInvalidParentType(frame);
                }
            } else markInvalidParentType(frame);
        }

        private void addParentId(Frame frame, String rawParent) {
            String trimmed = caseInsensitiveIds ? rawParent.strip().toLowerCase(Locale.ROOT) : rawParent.strip();
            if (trimmed.isEmpty()) markInvalidParentType(frame);
            else frame.parents.add(trimmed);
        }

        private void markInvalidParentType(Frame frame) {
            diagnostics.error(frame.section, extendsKey, "Expected non-blank parent template ID string or list");
            frame.invalid = true;
        }

        private void reportCycle(Frame frame, String parentId, int cycleStart) {
            StringBuilder chain = new StringBuilder();
            for (int i = cycleStart, n = stack.size(); i < n; i++) {
                if (!chain.isEmpty()) chain.append(" -> ");
                chain.append(stack.get(i).id);
            }
            chain.append(" -> ").append(parentId);
            diagnostics.error(frame.section, extendsKey, "Circular template inheritance: " + chain);
        }

        private void reportMissingParent(Frame frame, String parentId) {
            String hint = ConfigDiagnostics.closestMatch(parentId, rawEntries.keySet());
            diagnostics.error(frame.section, extendsKey, "Missing parent template '" + parentId + "'"
                    + (hint != null ? ". Did you mean '" + hint + "'?" : ""));
        }

        private Map<String, Object> stripDirectives(Map<String, Object> source) {
            boolean hasExt = source.containsKey(extendsKey);
            boolean hasAbs = abstractKey != null && source.containsKey(abstractKey);
            if (!hasExt && !hasAbs) return source;
            Map<String, Object> copy = new LinkedHashMap<>(source.size());
            for (var entry : source.entrySet()) {
                String k = entry.getKey();
                if (!k.equals(extendsKey) && (abstractKey == null || !k.equals(abstractKey))) copy.put(k, entry.getValue());
            }
            return Collections.unmodifiableMap(copy);
        }

        private boolean isAbstract(YamlSection section) { return abstractKey != null && section.boolValue(abstractKey, false); }
    }

    private static final class Frame {
        final String id;
        final YamlSection section;
        final List<String> parents = new ArrayList<>(2);
        Map<String, Object> mergedMap = Map.of();
        boolean interpolated, invalid;
        int nextParent;
        Frame(String id, YamlSection section) { this.id = id; this.section = section; }
    }
}
