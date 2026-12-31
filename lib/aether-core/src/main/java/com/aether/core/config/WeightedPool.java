package com.aether.core.config;

import com.aether.core.contract.ZeroAlloc;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;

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

    /** Creates a single-entry pool with weight {@code 1.0}. */
    public static WeightedPool ofSingle(String id) {
        Objects.requireNonNull(id, "id");
        String stripped = id.strip();
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException("Weighted pool id must not be blank");
        }
        return new WeightedPool(new String[]{stripped.toLowerCase(Locale.ROOT)}, new double[]{1.0D}, 1.0D);
    }

    /** Parses a scalar or sequence YAML node into a weighted pool, throwing on errors. */
    public static WeightedPool parseNode(@Nullable YamlNode node) {
        if (node == null) {
            return EMPTY;
        }
        ConfigDiagnostics diag = new ConfigDiagnostics();
        WeightedPool parsed = parseNonNullNode(node, diag);
        diag.throwIfErrors("WeightedPool");
        return parsed;
    }

    /** Parses a scalar or sequence YAML node (strings or {@code {id, weight}} mappings) into a weighted pool. */
    public static WeightedPool parseNode(@Nullable YamlNode node, ConfigDiagnostics diag) {
        Objects.requireNonNull(diag, "diag");
        if (node == null) {
            return EMPTY;
        }
        return parseNonNullNode(node, diag);
    }

    private static WeightedPool parseNonNullNode(YamlNode node, ConfigDiagnostics diag) {
        if (node instanceof YamlNode.Scalar scalar) {
            PoolBuilder builder = new PoolBuilder(1);
            parseScalarEntry(scalar.asString(), scalar.span(), scalar.path(), builder, diag);
            return builder.build();
        }
        if (node instanceof YamlNode.Seq seq) {
            return parseSequence(seq, diag);
        }
        diag.warn(node.span(), node.path(), "Expected scalar or sequence for weighted pool");
        return EMPTY;
    }

    /** Parses string entries formatted as {@code "id"} or {@code "id:weight"}, throwing on errors. */
    public static WeightedPool parseList(List<String> rawEntries) {
        Objects.requireNonNull(rawEntries, "rawEntries");
        if (rawEntries.isEmpty()) {
            return EMPTY;
        }
        ConfigDiagnostics diag = new ConfigDiagnostics();
        WeightedPool parsed = parseListTrusted(rawEntries, diag);
        diag.throwIfErrors("WeightedPool");
        return parsed;
    }

    /** Parses string entries formatted as {@code "id"} or {@code "id:weight"}, warning on invalid weights. */
    public static WeightedPool parseList(List<String> rawEntries, ConfigDiagnostics diag) {
        Objects.requireNonNull(rawEntries, "rawEntries");
        Objects.requireNonNull(diag, "diag");
        if (rawEntries.isEmpty()) {
            return EMPTY;
        }
        return parseListTrusted(rawEntries, diag);
    }

    private static WeightedPool parseListTrusted(List<String> rawEntries, ConfigDiagnostics diag) {
        PoolBuilder builder = new PoolBuilder(rawEntries.size());
        for (String raw : rawEntries) {
            parseScalarEntry(Objects.requireNonNull(raw, "rawEntry"), null, "", builder, diag);
        }
        return builder.build();
    }

    private static WeightedPool parseSequence(YamlNode.Seq seq, ConfigDiagnostics diag) {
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
            } else {
                diag.warn(elem.span(), elem.path(), "Ignoring non-scalar, non-mapping weighted pool entry");
            }
        }
        return builder.build();
    }

    private static void parseMappingEntry(
            YamlNode.Mapping mapping, PoolBuilder builder, ConfigDiagnostics diag
    ) {
        YamlFieldReader r = mapping.reader(diag);
        String id = r.optNullable("id", YamlCodec.NON_BLANK_STRING);
        YamlNode weightNode = r.node("weight");
        double weight = 1.0D;
        if (weightNode != null) {
            Double parsedWeight = YamlCodec.DOUBLE.decode(weightNode, diag);
            if (parsedWeight == null) {
                return;
            }
            weight = parsedWeight;
        }
        if (id == null) {
            diag.warn(mapping.span(), mapping.path(), "Weighted pool mapping entry missing non-blank 'id'");
            return;
        }
        if (weight <= 0.0D) {
            diag.warn(mapping.span(), mapping.fullPath("weight"), "Weighted pool weight must be positive and finite");
            return;
        }
        builder.add(id.strip().toLowerCase(Locale.ROOT), weight);
    }

    private static void parseScalarEntry(
            String raw,
            @Nullable SourceSpan span,
            String path,
            PoolBuilder builder,
            ConfigDiagnostics diag
    ) {
        if (raw.isBlank()) {
            return;
        }
        String stripped = raw.strip();
        int colon = stripped.lastIndexOf(':');
        String id = stripped;
        double weight = 1.0D;
        if (colon > 0 && colon < stripped.length() - 1) {
            String suffix = stripped.substring(colon + 1).strip();
            try {
                weight = Double.parseDouble(suffix);
                id = stripped.substring(0, colon).strip();
            } catch (NumberFormatException ignored) {
                weight = 1.0D;
            }
        }
        if (id.isEmpty() || !(weight > 0.0D && Double.isFinite(weight))) {
            diag.warn(span, path, "Ignoring invalid weighted pool entry '" + stripped + "'");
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
        return ids[index(cumulative, rng.nextDouble() * total)];
    }

    /** First cumulative weight at or above the ticket, for positive weights in original order. */
    @ZeroAlloc
    public static int index(double[] cumulative, double ticket) {
        int low = 0;
        int high = cumulative.length - 1;
        if (high < 0) return -1;
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (ticket <= cumulative[mid]) high = mid;
            else low = mid + 1;
        }
        return low;
    }

    /** A prevalidated positive weight and an eligibility check for the current draw. */
    public interface Entry<C> {
        double weight();
        boolean eligible(Predicate<C> test);
    }

    /**
     * Checks each entry once. Returns -1 for no eligible entries. A caller-owned used mask
     * prefers unused entries until exhausted, then allows repeats without resetting the mask.
     */
    public static <C> int filteredIndex(
            List<? extends Entry<C>> entries, double roll, boolean @Nullable [] used, Predicate<C> test
    ) {
        int n = entries.size();
        validateDraw(n, roll, used);
        long bits = 0;
        long[] large = n <= Long.SIZE ? null : new long[Math.ceilDiv(n, Long.SIZE)];
        double available = 0, all = 0;
        for (int i = 0; i < n; i++) {
            var entry = entries.get(i);
            if (!entry.eligible(test)) continue;
            if (large == null) bits |= 1L << i;
            else large[i >>> 6] |= 1L << i;
            all += entry.weight();
            if (used == null || !used[i]) available += entry.weight();
        }
        if (all == 0) return -1;
        if (!Double.isFinite(all)) throw new IllegalArgumentException("Non-finite pool weight");
        if (available == 0) {
            used = null;
            available = all;
        }
        return select(entries, roll * available, used, large, bits);
    }

    private static void validateDraw(int size, double roll, boolean @Nullable [] used) {
        if (!(roll >= 0 && roll < 1)) throw new IllegalArgumentException("Roll must be in [0, 1)");
        if (used != null && used.length != size) throw new IllegalArgumentException("Invalid used mask length");
    }

    private static int select(
            List<? extends Entry<?>> entries, double ticket, boolean @Nullable [] used, long @Nullable [] large, long bits
    ) {
        int chosen = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (used != null && used[i]) continue;
            long word = large == null ? bits : large[i >>> 6];
            if ((word & (1L << i)) == 0) continue;
            chosen = i;
            ticket -= entries.get(i).weight();
            if (ticket <= 0) break;
        }
        if (used != null && chosen >= 0) used[chosen] = true;
        return chosen;
    }
}
