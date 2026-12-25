package com.aether.engine.world.chunk;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Primitive-long concurrent hash table backed by Moonrise's
 * {@link ConcurrentChainedLong2ObjectHashTable}, exposing non-blocking reads and
 * atomic updates without leaking {@code ca.spottedleaf.concurrentutil} types.
 *
 * @param <V> non-null value type
 */
@ThreadSafe
public final class ConcurrentLongTable<V> {

    private final ConcurrentChainedLong2ObjectHashTable<V> table;

    /** Creates an empty table with default capacity. */
    public ConcurrentLongTable() {
        this(new ConcurrentChainedLong2ObjectHashTable<>());
    }

    private ConcurrentLongTable(ConcurrentChainedLong2ObjectHashTable<V> table) {
        this.table = table;
    }

    /** Creates an empty table sized for at least {@code initialCapacity} buckets. */
    public static <V> ConcurrentLongTable<V> withCapacity(int initialCapacity) {
        if (initialCapacity < 1) {
            throw new IllegalArgumentException("initialCapacity must be >= 1: " + initialCapacity);
        }
        return new ConcurrentLongTable<>(ConcurrentChainedLong2ObjectHashTable.createWithCapacity(initialCapacity));
    }

    /** Returns the value mapped to {@code key}, or {@code null} when absent. */
    @HotPath
    public @Nullable V get(long key) {
        return table.get(key);
    }

    /** Returns {@code true} if {@code key} is currently mapped. */
    @HotPath
    public boolean containsKey(long key) {
        return table.containsKey(key);
    }

    /** Returns the current entry count. */
    @HotPath
    public int size() {
        return table.size();
    }

    /** Returns {@code true} when the table contains no entries. */
    @HotPath
    public boolean isEmpty() {
        return table.isEmpty();
    }

    /** Associates {@code value} with {@code key} and returns the previous value, if any. */
    public @Nullable V put(long key, V value) {
        return table.put(key, Objects.requireNonNull(value, "value"));
    }

    /** Inserts {@code value} for {@code key} only when absent and returns the existing value, if any. */
    public @Nullable V putIfAbsent(long key, V value) {
        return table.putIfAbsent(key, Objects.requireNonNull(value, "value"));
    }

    /** Removes the mapping for {@code key} and returns its previous value, if any. */
    public @Nullable V remove(long key) {
        return table.remove(key);
    }

    /** Removes {@code key} only if currently mapped to {@code expected}. */
    public boolean remove(long key, V expected) {
        Objects.requireNonNull(expected, "expected");
        // Moonrise remove/removeIf return the observed value even when unmatched; track match state explicitly.
        boolean[] removed = new boolean[1];
        table.removeIf(key, cur -> {
            boolean match = cur == expected || expected.equals(cur);
            removed[0] = match;
            return match;
        });
        return removed[0];
    }

    /** Atomically removes the mapping for {@code key} if {@code predicate} matches its current value. */
    public @Nullable V removeIf(long key, Predicate<? super V> predicate) {
        Objects.requireNonNull(predicate, "predicate");
        boolean[] removed = new boolean[1];
        V observed = table.removeIf(key, cur -> {
            boolean match = predicate.test(cur);
            removed[0] = match;
            return match;
        });
        return removed[0] ? observed : null;
    }

    /**
     * Removes every entry whose value matches {@code predicate}, verifying identity before deletion
     * so concurrent replacements are preserved, and returns the count of removed entries.
     */
    public int removeIfValue(Predicate<? super V> predicate) {
        Objects.requireNonNull(predicate, "predicate");
        int removed = 0;
        var it = table.entryIterator();
        while (it.hasNext()) {
            var entry = it.next();
            V val = entry.getValue();
            if (val != null && predicate.test(val)
                    && removeIf(entry.getKey(), cur -> cur == val) != null) {
                removed++;
            }
        }
        return removed;
    }

    /** Visits every non-null value currently observed during iteration. */
    public void forEachValue(Consumer<? super V> consumer) {
        Objects.requireNonNull(consumer, "consumer");
        var it = table.valueIterator();
        while (it.hasNext()) {
            V val = it.next();
            if (val != null) {
                consumer.accept(val);
            }
        }
    }

    /** Removes all entries from the table. */
    public void clear() {
        table.clear();
    }
}
