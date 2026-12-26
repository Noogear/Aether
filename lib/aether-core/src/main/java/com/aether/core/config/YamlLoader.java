package com.aether.core.config;

import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.composer.Composer;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeId;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.parser.ParserImpl;
import org.yaml.snakeyaml.reader.StreamReader;
import org.yaml.snakeyaml.resolver.Resolver;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Safe YAML loader wired directly to Paper 26.3's bundled SnakeYAML 2.2
 * ({@link ParserImpl} + {@link Composer} + {@link SafeConstructor}, sharing immutable options/resolver
 * tables and packing 1-based line/column spans into primitive FastUtil {@code long} maps).
 */
public final class YamlLoader {

    private static final LoaderOptions SHARED_OPTIONS = newHardenedLoaderOptions();
    private static final Resolver SHARED_RESOLVER = new Resolver() {
        @Override
        public Tag resolve(NodeId kind, String value, boolean implicit) {
            Tag tag = super.resolve(kind, value, implicit);
            if (implicit && Tag.BOOL.equals(tag) && !"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                return Tag.STR;
            }
            return tag;
        }
    };

    private YamlLoader() {}

    public static YamlSection parseString(String yamlText) {
        return parseStringTrusted("<inline>", Objects.requireNonNull(yamlText, "yamlText"), YamlLoadOptions.DEFAULT, null);
    }

    public static YamlSection parseString(
            String sourceName, String yamlText, YamlLoadOptions options, @Nullable ConfigDiagnostics diagnostics
    ) {
        return parseStringTrusted(
                Objects.requireNonNull(sourceName, "sourceName"),
                Objects.requireNonNull(yamlText, "yamlText"),
                Objects.requireNonNull(options, "options"),
                diagnostics
        );
    }

    private static YamlSection parseStringTrusted(
            String sourceName, String yamlText, YamlLoadOptions options, @Nullable ConfigDiagnostics diagnostics
    ) {
        if (yamlText.isBlank()) {
            return "<inline>".equals(sourceName) ? YamlSection.EMPTY : YamlSection.empty(sourceName);
        }
        SafeNodeConstructor constructor = new SafeNodeConstructor(SHARED_OPTIONS);
        try {
            Composer composer = new Composer(
                    new ParserImpl(new StreamReader(yamlText), SHARED_OPTIONS), SHARED_RESOLVER, SHARED_OPTIONS
            );
            return buildSection(sourceName, composer.getSingleNode(), constructor, options, diagnostics);
        } catch (YAMLException ex) {
            return handleYamlError(sourceName, ex, diagnostics);
        }
    }

    /** Reads a bundled YAML resource and closes its stream. */
    public static YamlSection loadResource(Class<?> owner, String path) {
        try (var input = owner.getResourceAsStream(path)) {
            return loadStream(Objects.requireNonNull(input, path));
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed closing YAML resource " + path, ex);
        }
    }

    public static YamlSection loadStream(InputStream input) {
        Objects.requireNonNull(input, "input");
        try {
            return parseStringTrusted("<stream>", new String(input.readAllBytes(), StandardCharsets.UTF_8),
                    YamlLoadOptions.DEFAULT, null);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading YAML stream", ex);
        }
    }

    public static YamlSection loadFile(Path path) {
        Objects.requireNonNull(path, "path");
        String source = path.getFileName() != null ? path.getFileName().toString() : path.toString();
        return loadFileTrusted(source, path, YamlLoadOptions.DEFAULT, null);
    }

    public static YamlSection loadFile(
            String sourceName, Path path, YamlLoadOptions options, @Nullable ConfigDiagnostics diagnostics
    ) {
        return loadFileTrusted(
                Objects.requireNonNull(sourceName, "sourceName"),
                Objects.requireNonNull(path, "path"),
                Objects.requireNonNull(options, "options"),
                diagnostics
        );
    }

    private static YamlSection loadFileTrusted(
            String sourceName, Path path, YamlLoadOptions options, @Nullable ConfigDiagnostics diagnostics
    ) {
        if (!Files.exists(path)) {
            if (diagnostics != null) {
                diagnostics.error(SourceSpan.ofSource(sourceName), "", "YAML file does not exist: " + path);
                return YamlSection.empty(sourceName);
            }
            throw new UncheckedIOException("YAML file does not exist: " + path, new NoSuchFileException(path.toString()));
        }
        return readFileContents(sourceName, path, options, diagnostics);
    }

    /** Loads a YAML file when present, returning an empty section if it does not exist on disk. */
    public static YamlSection loadFileIfExists(
            String sourceName, Path path, YamlLoadOptions options, @Nullable ConfigDiagnostics diagnostics
    ) {
        Objects.requireNonNull(sourceName, "sourceName");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(options, "options");
        if (!Files.exists(path)) return YamlSection.empty(sourceName);
        return readFileContents(sourceName, path, options, diagnostics);
    }

    private static YamlSection readFileContents(
            String sourceName, Path path, YamlLoadOptions options, @Nullable ConfigDiagnostics diagnostics
    ) {
        try {
            return parseStringTrusted(sourceName, Files.readString(path, StandardCharsets.UTF_8), options, diagnostics);
        } catch (IOException ex) {
            if (diagnostics != null) {
                diagnostics.error(SourceSpan.ofSource(sourceName), "", "Failed reading YAML file: " + ex.getMessage());
                return YamlSection.empty(sourceName);
            }
            throw new UncheckedIOException("Failed reading YAML file: " + path, ex);
        }
    }

    static LoaderOptions newHardenedLoaderOptions() {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setAllowRecursiveKeys(false);
        options.setMaxAliasesForCollections(50);
        options.setNestingDepthLimit(50);
        return options;
    }

    private static YamlSection buildSection(
            String sourceName, @Nullable Node root, SafeNodeConstructor constructor,
            YamlLoadOptions options, @Nullable ConfigDiagnostics diagnostics
    ) {
        if (root == null) return YamlSection.empty(sourceName);
        SourceSpan docSpan = spanFromMark(sourceName, root.getStartMark());
        if (!(root instanceof MappingNode mappingNode)) {
            String msg = "Expected YAML mapping at document root, got: " + root.getNodeId();
            if (diagnostics != null) {
                diagnostics.error(docSpan, "", msg);
                return YamlSection.empty(sourceName);
            }
            throw new IllegalArgumentException(docSpan.format() + ": " + msg);
        }
        Object2LongMap<String> packedSpans = collectPackedSpansIfEnabled(mappingNode, options.trackSpans());
        Object constructed = constructor.constructSafe(root);
        if (!(constructed instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Expected YAML mapping at document root");
        }
        Map<String, Object> normalized = YamlSection.normalizeMap(map);
        ConfigInterpolator interp = options.interpolator();
        boolean[] touched = interp.isEnabled() ? new boolean[1] : null;
        Map<String, Object> finalMap = interp.interpolateMapPacked(normalized, sourceName, packedSpans, docSpan, diagnostics, touched);
        return new YamlSection(finalMap, sourceName, "", packedSpans, touched != null && touched[0]);
    }

    private static Object2LongMap<String> collectPackedSpansIfEnabled(MappingNode mappingNode, boolean trackSpans) {
        if (!trackSpans) return Object2LongMaps.emptyMap();
        Object2LongOpenHashMap<String> spans = new Object2LongOpenHashMap<>(Math.max(4, mappingNode.getValue().size() * 2));
        spans.defaultReturnValue(0L);
        collectSpans("", mappingNode, spans);
        return Object2LongMaps.unmodifiable(spans);
    }

    private static YamlSection handleYamlError(String sourceName, YAMLException ex, @Nullable ConfigDiagnostics diagnostics) {
        SourceSpan span = SourceSpan.ofSource(sourceName);
        String msg = ex.getMessage() != null ? ex.getMessage() : "Invalid YAML syntax";
        if (ex instanceof MarkedYAMLException marked) {
            Mark mark = marked.getProblemMark() != null ? marked.getProblemMark() : marked.getContextMark();
            span = spanFromMark(sourceName, mark);
            if (marked.getProblem() != null) msg = marked.getProblem();
        }
        if (diagnostics != null) {
            diagnostics.error(span, "", msg);
            return YamlSection.empty(sourceName);
        }
        throw new IllegalArgumentException(span.format() + ": " + msg, ex);
    }

    private static void collectSpans(String prefix, MappingNode mapping, Object2LongOpenHashMap<String> out) {
        List<NodeTuple> tuples = mapping.getValue();
        for (int i = 0, n = tuples.size(); i < n; i++) {
            NodeTuple tuple = tuples.get(i);
            if (!(tuple.getKeyNode() instanceof ScalarNode keyNode)) continue;
            String path = prefix.isEmpty() ? keyNode.getValue() : prefix + "." + keyNode.getValue();
            Mark mark = keyNode.getStartMark();
            if (mark != null) out.putIfAbsent(path, YamlSection.packSpan(mark.getLine() + 1, mark.getColumn() + 1));
            collectValueSpans(path, tuple.getValueNode(), out);
        }
    }

    private static void collectValueSpans(String path, Node valueNode, Object2LongOpenHashMap<String> out) {
        if (valueNode instanceof MappingNode childMap) {
            collectSpans(path, childMap, out);
        } else if (valueNode instanceof SequenceNode seq) {
            List<Node> elems = seq.getValue();
            for (int i = 0, n = elems.size(); i < n; i++) {
                Node elem = elems.get(i);
                String elemPath = path + "[" + i + "]";
                Mark mark = elem.getStartMark();
                if (mark != null) out.putIfAbsent(elemPath, YamlSection.packSpan(mark.getLine() + 1, mark.getColumn() + 1));
                if (elem instanceof MappingNode elemMap) collectSpans(elemPath, elemMap, out);
            }
        }
    }

    private static SourceSpan spanFromMark(String source, @Nullable Mark mark) {
        return mark == null ? SourceSpan.ofSource(source) : new SourceSpan(source, mark.getLine() + 1, mark.getColumn() + 1);
    }

    private static final class SafeNodeConstructor extends SafeConstructor {
        SafeNodeConstructor(LoaderOptions options) { super(options); }
        Object constructSafe(Node node) { return constructObject(node); }
    }
}
