package com.aether.core.config;

import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.StringReader;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Comment-preserving YAML mapping editor backed by SnakeYAML 2.2's native AST
 * ({@link Yaml#compose} / {@link Yaml#serialize} with {@code processComments=true}).
 * Mutates scalars, nested mappings, and entries structurally with spec-compliant escaping
 * while retaining surrounding comments and formatting.
 */
public final class YamlEditor {
    private final Yaml yaml;
    private final MappingNode root;

    private YamlEditor(Yaml yaml, MappingNode root) {
        this.yaml = yaml;
        this.root = root;
    }

    /** Parses a YAML mapping document (or blank text as an empty mapping) for structural editing. */
    public static YamlEditor parse(String source) {
        Objects.requireNonNull(source, "source");
        Yaml yaml = YamlSync.newCommentAwareYaml();
        if (source.isBlank()) {
            return new YamlEditor(yaml, new MappingNode(Tag.MAP, new ArrayList<>(), DumperOptions.FlowStyle.BLOCK));
        }
        Node composed;
        try {
            composed = yaml.compose(new StringReader(source));
        } catch (YAMLException ex) {
            throw new IllegalArgumentException("Invalid YAML document: " + ex.getMessage(), ex);
        }
        if (composed == null) {
            return new YamlEditor(yaml, new MappingNode(Tag.MAP, new ArrayList<>(), DumperOptions.FlowStyle.BLOCK));
        }
        if (!(composed instanceof MappingNode map)) {
            throw new IllegalArgumentException("Expected YAML mapping root");
        }
        return new YamlEditor(yaml, map);
    }

    /** Returns {@code true} if the given key path exists in this mapping tree. */
    public boolean contains(String... path) {
        requirePath(path);
        MappingNode parent = navigate(path, path.length - 1);
        return parent != null && findIndex(parent, path[path.length - 1]) >= 0;
    }

    /** Returns {@code true} if the given key path points to a YAML mapping node. */
    public boolean isMapping(String... path) {
        requirePath(path);
        return navigate(path, path.length) != null;
    }

    /**
     * Updates an existing entry in place (preserving its key and value comments) or appends a new entry
     * to the parent mapping located at {@code path[0..n-2]}.
     */
    public YamlEditor set(Object value, String... path) {
        Objects.requireNonNull(value, "value");
        requirePath(path);
        MappingNode parent = requireParent(path);
        putNode(parent, path[path.length - 1], yaml.represent(value));
        return this;
    }

    /**
     * Inserts or replaces a mapping node at {@code path} using the requested flow or block style,
     * preserving existing key comments if replacing an entry.
     */
    public YamlEditor putMapping(Map<String, ?> entries, boolean flowStyle, String... path) {
        Objects.requireNonNull(entries, "entries");
        requirePath(path);
        MappingNode parent = requireParent(path);
        var tuples = new ArrayList<NodeTuple>(entries.size());
        for (var entry : entries.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), "entry key");
            Object val = Objects.requireNonNull(entry.getValue(), "entry value");
            tuples.add(new NodeTuple(yaml.represent(key), yaml.represent(val)));
        }
        var style = flowStyle ? DumperOptions.FlowStyle.FLOW : DumperOptions.FlowStyle.BLOCK;
        putNode(parent, path[path.length - 1], new MappingNode(Tag.MAP, tuples, style));
        return this;
    }

    /** Removes the entry at {@code path}, returning {@code true} if it existed. */
    public boolean remove(String... path) {
        requirePath(path);
        MappingNode parent = navigate(path, path.length - 1);
        if (parent == null) return false;
        int idx = findIndex(parent, path[path.length - 1]);
        if (idx < 0) return false;
        parent.getValue().remove(idx);
        return true;
    }

    /** Serializes the mutated AST back to YAML text with comments intact. */
    public String render() {
        if (root.getValue().isEmpty()
                && (root.getBlockComments() == null || root.getBlockComments().isEmpty())
                && (root.getEndComments() == null || root.getEndComments().isEmpty())) {
            return "";
        }
        var writer = new StringWriter();
        yaml.serialize(root, writer);
        return writer.toString();
    }

    private void putNode(MappingNode parent, String leafKey, Node replacement) {
        var tuples = parent.getValue();
        int idx = findIndex(parent, leafKey);
        if (idx >= 0) {
            NodeTuple existing = tuples.get(idx);
            copyComments(existing.getValueNode(), replacement);
            tuples.set(idx, new NodeTuple(existing.getKeyNode(), replacement));
        } else {
            tuples.add(new NodeTuple(yaml.represent(leafKey), replacement));
        }
    }

    private MappingNode requireParent(String[] path) {
        MappingNode parent = navigate(path, path.length - 1);
        if (parent == null) {
            throw new IllegalArgumentException("Missing parent mapping for path: " + String.join(".", path));
        }
        return parent;
    }

    private @Nullable MappingNode navigate(String[] path, int endExclusive) {
        MappingNode current = root;
        for (int i = 0; i < endExclusive; i++) {
            int idx = findIndex(current, path[i]);
            if (idx < 0) return null;
            Node child = current.getValue().get(idx).getValueNode();
            if (!(child instanceof MappingNode next)) return null;
            current = next;
        }
        return current;
    }

    private static int findIndex(MappingNode map, String key) {
        List<NodeTuple> tuples = map.getValue();
        for (int i = 0, n = tuples.size(); i < n; i++) {
            if (tuples.get(i).getKeyNode() instanceof ScalarNode scalar && key.equals(scalar.getValue())) {
                return i;
            }
        }
        return -1;
    }

    private static void copyComments(Node from, Node to) {
        if (from.getBlockComments() != null) to.setBlockComments(from.getBlockComments());
        if (from.getInLineComments() != null) to.setInLineComments(from.getInLineComments());
        if (from.getEndComments() != null) to.setEndComments(from.getEndComments());
    }

    private static void requirePath(String[] path) {
        Objects.requireNonNull(path, "path");
        if (path.length == 0) throw new IllegalArgumentException("YAML path must not be empty");
        for (String segment : path) {
            if (segment == null || segment.isEmpty()) {
                throw new IllegalArgumentException("YAML path segment must not be null or empty");
            }
        }
    }
}
