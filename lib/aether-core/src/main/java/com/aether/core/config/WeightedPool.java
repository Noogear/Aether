package com.aether.core.config;

import com.aether.core.contract.ZeroAlloc;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Immutable weighted random identifier pool decoded from scalar strings, {@code "id:weight"} lists,
 * or mapping entries with explicit {@code id} and {@code weight} fields.
 */
public final class WeightedPool {

    /** Shared empty pool returning {@code null} on {@link #pick(ThreadLocalRandom)}. */
    public static final WeightedPool EMPTY = new WeightedPool(new String[0], new double[0], 0.0D);

    private static final class PoolBuilder {
        String[] ids;
        double[] weights;
        int size;

        PoolBuilder(int capacity) {
            int init = Math.max(4, capacity);
            this.ids = new String[init];
            this.weights = new double[init];
        }

        void add(String id, double weight) {
            if (size == ids.length) {
                int next = ids.length * 2;
                ids = Arrays.copyOf(ids, next);
                weights = Arrays.copyOf(weights, next);
            }
            ids[size] = id;
            weights[size] = weight;
            size++;
        }

        WeightedPool build() {
            if (size == 0) {
                return EMPTY;
            }
            String[] outIds = Arrays.copyOf(ids, size);
            double[] cum = new double[size];
            double sum = 0.0D;
            for (int i = 0; i < size; i++) {
                sum += weights[i];
                cum[i] = sum;
            }
            return new WeightedPool(outIds, cum, sum);
        }
    }

    private final String[] ids;
    private final double[] cumulative;
    private final double total;

    private WeightedPool(String[] ids, double[] cumulative, double total) {
        this.ids = ids;
        this.cumulative = cumulative;
        this.total = total;
    }

    /** Creates a single-entry pool with weight {@code 1.0}, or {@link #EMPTY} when blank. */
    public static WeightedPool ofSingle(@Nullable String id) {
        if (id == null || id.isBlank()) {
            return EMPTY;
        }
        return new WeightedPool(new String[]{id.trim().toLowerCase(Locale.ROOT)}, new double[]{1.0D}, 1.0D);
    }

    /** Parses a scalar or sequence YAML node into a weighted pool without diagnostics. */
    public static WeightedPool parseNode(@Nullable YamlNode node) {
        return parseNode(node, null);
    }

    /** Parses a scalar or sequence YAML node (strings or {@code {id, weight}} mappings) into a weighted pool. */
    public static WeightedPool parseNode(@Nullable YamlNode node, @Nullable ConfigDiagnostics diag) {
        if (node == null) {
            return EMPTY;
        }
        if (node instanceof YamlNode.Scalar scalar) {
            return parseList(List.of(scalar.asString()), diag);
        }
        if (node instanceof YamlNode.Seq seq) {
            return parseSequence(seq, diag);
        }
        if (diag != null) {
            diag.warn(node.span(), node.path(), "Expected scalar or sequence for weighted pool");
        }
        return EMPTY;
    }

    /** Parses string entries formatted as {@code "id"} or {@code "id:weight"} without diagnostics. */
    public static WeightedPool parseList(List<String> rawEntries) {
        return parseList(rawEntries, null);
    }

    /** Parses string entries formatted as {@code "id"} or {@code "id:weight"}, warning on invalid weights. */
    public static WeightedPool parseList(List<String> rawEntries, @Nullable ConfigDiagnostics diag) {
        if (rawEntries.isEmpty()) {
            return EMPTY;
        }
        PoolBuilder builder = new PoolBuilder(rawEntries.size());
        for (String raw : rawEntries) {
            parseScalarEntry(raw, null, null, builder, diag);
        }
        return builder.build();
    }

    private static WeightedPool parseSequence(YamlNode.Seq seq, @Nullable ConfigDiagnostics diag) {
        int n = seq.size();
        if (n == 0) {
            return EMPTY;
        }
        PoolBuilder builder = new PoolBuilder(n);
        for (int i = 0; i < n; i++) {
            YamlNode elem = seq.get(i);
            if (elem instanceof YamlNode.Scalar scalar) {
                parseScalarEntry(scalar.asString(), scalar.span(), scalar.path(), builder, diag);
            } else if (elem instanceof YamlNode.Mapping mapping) {
                parseMappingEntry(mapping, builder, diag);
            } else if (diag != null) {
                diag.warn(elem.span(), elem.path(), "Ignoring non-scalar, non-mapping weighted pool entry");
            }
        }
        return builder.build();
    }

    private static void parseMappingEntry(
            YamlNode.Mapping mapping, PoolBuilder builder, @Nullable ConfigDiagnostics diag
    ) {
        ConfigDiagnostics targetDiag = diag != null ? diag : new ConfigDiagnostics();
        YamlFieldReader r = mapping.reader(targetDiag);
        String id = r.optNullable("id", YamlCodec.NON_BLANK_STRING);
        double weight = r.opt("weight", YamlCodec.DOUBLE, 1.0D);
        if (id == null) {
            if (diag != null) {
                diag.warn(mapping.span(), mapping.path(), "Weighted pool mapping entry missing non-blank 'id'");
            }
            return;
        }
        if (!(weight > 0.0D && Double.isFinite(weight))) {
            if (diag != null) {
                diag.warn(mapping.span(), mapping.fullPath("weight"), "Weighted pool weight must be positive and finite");
            }
            return;
        }
        builder.add(id.trim().toLowerCase(Locale.ROOT), weight);
    }

    private static void parseScalarEntry(
            @Nullable String raw,
            @Nullable SourceSpan span,
            @Nullable String path,
            PoolBuilder builder,
            @Nullable ConfigDiagnostics diag
    ) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        String trimmed = raw.trim();
        int colon = trimmed.lastIndexOf(':');
        String id = trimmed;
        double weight = 1.0D;
        if (colon > 0 && colon < trimmed.length() - 1) {
            String suffix = trimmed.substring(colon + 1).trim();
            try {
                weight = Double.parseDouble(suffix);
                id = trimmed.substring(0, colon).trim();
            } catch (NumberFormatException ignored) {
                weight = 1.0D;
            }
        }
        if (id.isEmpty() || !(weight > 0.0D && Double.isFinite(weight))) {
            if (diag != null && span != null && path != null) {
                diag.warn(span, path, "Ignoring invalid weighted pool entry '" + trimmed + "'");
            }
            return;
        }
        builder.add(id.toLowerCase(Locale.ROOT), weight);
    }

    public List<String> ids() { return List.of(ids); }

    public String idAt(int index) { return ids[index]; }

    public boolean isEmpty() { return ids.length == 0; }

    public int size() { return ids.length; }

    /** Selects an entry proportionally by weight without heap allocation. */
    @ZeroAlloc
    public @Nullable String pick(ThreadLocalRandom rng) {
        int n = ids.length;
        if (n == 0) {
            return null;
        }
        if (n == 1) {
            return ids[0];
        }
        double target = rng.nextDouble() * total;
        for (int i = 0; i < n; i++) {
            if (target <= cumulative[i]) {
                return ids[i];
            }
        }
        return ids[n - 1];
    }
}
