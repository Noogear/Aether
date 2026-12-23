package com.aether.pets.app.config;

import com.aether.core.config.YamlNode;
import com.aether.core.contract.ZeroAlloc;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/** Weighted random pool of action IDs decoded from single strings or {@code "id:weight"} lists. */
public final class WeightedPool {
    public static final WeightedPool EMPTY = new WeightedPool(new String[0], new double[0], 0.0D);

    private final String[] ids;
    private final double[] cumulative;
    private final double total;

    private WeightedPool(String[] ids, double[] cumulative, double total) {
        this.ids = ids;
        this.cumulative = cumulative;
        this.total = total;
    }

    public static WeightedPool ofSingle(@Nullable String id) {
        return (id == null || id.isBlank()) ? EMPTY : new WeightedPool(new String[]{id.trim().toLowerCase(Locale.ROOT)}, new double[]{1.0D}, 1.0D);
    }

    public static WeightedPool parseNode(@Nullable YamlNode node) {
        if (node == null) {
            return EMPTY;
        }
        if (node instanceof YamlNode.Scalar scalar) {
            return parseList(List.of(scalar.asString()));
        }
        if (node instanceof YamlNode.Seq seq) {
            List<String> items = new ArrayList<>(seq.size());
            for (int i = 0, n = seq.size(); i < n; i++) {
                if (seq.get(i) instanceof YamlNode.Scalar s) {
                    items.add(s.asString());
                }
            }
            return parseList(items);
        }
        return EMPTY;
    }

    public static WeightedPool parseList(List<String> rawEntries) {
        if (rawEntries.isEmpty()) {
            return EMPTY;
        }
        String[] idBuf = new String[rawEntries.size()];
        double[] cumBuf = new double[rawEntries.size()];
        int count = 0;
        double sum = 0.0D;
        for (String raw : rawEntries) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String trimmed = raw.trim();
            int colon = trimmed.lastIndexOf(':');
            String id = trimmed;
            double weight = 1.0D;
            if (colon > 0 && colon < trimmed.length() - 1) {
                try {
                    weight = Double.parseDouble(trimmed.substring(colon + 1).trim());
                    id = trimmed.substring(0, colon).trim();
                } catch (NumberFormatException ignored) {
                    weight = 1.0D;
                }
            }
            if (!id.isEmpty() && weight > 0.0D && Double.isFinite(weight)) {
                idBuf[count] = id.toLowerCase(Locale.ROOT);
                sum += weight;
                cumBuf[count] = sum;
                count++;
            }
        }
        if (count == 0) return EMPTY;
        return new WeightedPool(java.util.Arrays.copyOf(idBuf, count), java.util.Arrays.copyOf(cumBuf, count), sum);
    }

    public List<String> ids() { return List.of(ids); }
    public String idAt(int index) { return ids[index]; }

    public boolean isEmpty() { return ids.length == 0; }
    public int size() { return ids.length; }

    /** Selects an action ID proportionally by weight without heap allocation. */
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
