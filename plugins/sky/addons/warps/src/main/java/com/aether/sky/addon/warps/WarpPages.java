package com.aether.sky.addon.warps;

import java.util.Set;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.BitSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Predicate;

/** One filtered index per open view. Retains shared immutable sort order and at most one bit per candidate. */
final class WarpPages {
    record Order(int size, IntFunction<UUID> at) {
        static <T> Order of(List<T> rows, Function<T, UUID> key) {
            return new Order(rows.size(), i -> key.apply(rows.get(i)));
        }

        static Order ids(List<UUID> ids) { return new Order(ids.size(), ids::get); }

        UUID get(int position) { return at.apply(position); }
    }

    private static final int STRIDE = 64;
    private final Order rows;
    private final BitSet selected = new BitSet();
    private final IntArrayList starts = new IntArrayList();
    private final int matches;
    private final List<UUID> featured;

    WarpPages(Order rows, List<UUID> featured, boolean deduplicate, Predicate<UUID> include) {
        this.rows = rows;
        this.featured = List.copyOf(featured);
        var excluded = deduplicate ? Set.copyOf(featured) : Set.<UUID>of();
        int count = 0;
        for (int i = 0; i < rows.size(); i++) {
            UUID id = rows.get(i);
            if (excluded.contains(id) || !include.test(id)) continue;
            if (count++ % STRIDE == 0) starts.add(i);
            selected.set(i);
        }
        matches = count;
    }

    int count() { return matches; }

    List<UUID> featured() { return featured; }

    /** Seek through at most one checkpoint interval. Only the visible page allocates result references. */
    List<UUID> slice(int offset, int limit) {
        int start = Math.max(offset, 0);
        if (limit < 1 || start >= matches) return List.of();
        int position = starts.getInt(start / STRIDE);
        for (int i = start % STRIDE; i > 0; i--) position = selected.nextSetBit(position + 1);
        int length = Math.min(limit, matches - start);
        var ids = new java.util.ArrayList<UUID>(length);
        for (int i = 0; i < length; i++) {
            ids.add(rows.get(position));
            position = selected.nextSetBit(position + 1);
        }
        return ids;
    }
}
