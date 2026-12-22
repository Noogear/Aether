package com.aether.core.registry;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;

/**
 * Thread-safe, open-closed key/alias registry supporting priority overrides with automatic fallback,
 * owner-scoped bulk cleanup, monotonic invalidation {@link #epoch()}, lock-free immutable read
 * snapshots, and deterministic {@link Registration} handles compatible with {@code ResourceScope}.
 */
@ThreadSafe
public final class TypeRegistry<T> {

    public static final int DEFAULT_PRIORITY = 0;

    /** Immutable registered entry record exposing normalized key, aliases, owner, and priority. */
    public record Entry<T>(
            String primaryKey,
            List<String> aliases,
            T value,
            String owner,
            int priority,
            long sequence
    ) {
        public Entry {
            primaryKey = normalizeKey(primaryKey);
            aliases = List.copyOf(Objects.requireNonNull(aliases, "aliases"));
            value = Objects.requireNonNull(value, "value");
            owner = normalizeOwner(owner);
        }
    }

    private record ValuesSnapshot<T>(long epoch, List<T> values) {}
    private record ArraySnapshot<T>(long epoch, T[] array) {}

    private static final Comparator<Entry<?>> LOOKUP_ORDER = Comparator
            .<Entry<?>>comparingInt(Entry::priority).reversed()
            .thenComparing(Comparator.comparingLong((Entry<?> e) -> e.sequence()).reversed());

    private static final Comparator<Entry<?>> ITERATION_ORDER = Comparator
            .<Entry<?>>comparingInt(Entry::priority).reversed()
            .thenComparingLong(Entry::sequence);

    private final ConcurrentHashMap<String, List<Entry<T>>> byKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, List<Entry<T>>> byPrimary = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicLong epoch = new AtomicLong();
    private volatile @Nullable ValuesSnapshot<T> valuesSnapshot;
    private volatile @Nullable ArraySnapshot<T> arraySnapshot;

    public Registration register(String primaryKey, T value) {
        return register(primaryKey, value, "aether", DEFAULT_PRIORITY, List.of());
    }

    public Registration register(String primaryKey, T value, String owner, int priority, Collection<String> aliases) {
        String normPrimary = normalizeKey(primaryKey);
        List<String> normAliases = normalizeAliases(normPrimary, aliases);
        Entry<T> entry = new Entry<>(normPrimary, normAliases, value, owner, priority, sequence.incrementAndGet());
        insertInto(byPrimary, normPrimary, entry);
        insertInto(byKey, normPrimary, entry);
        for (int i = 0, n = normAliases.size(); i < n; i++) {
            insertInto(byKey, normAliases.get(i), entry);
        }
        bumpEpoch();
        AtomicBoolean closed = new AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) removeEntry(entry);
        };
    }

    /** O(1) lock-free lookup by primary key or alias, returning {@code null} when absent. */
    public @Nullable T find(@Nullable String key) {
        Entry<T> entry = findEntry(key);
        return entry != null ? entry.value() : null;
    }

    public T require(String key) {
        T found = find(key);
        if (found == null) throw new NoSuchElementException("No registered entry for key: " + key);
        return found;
    }

    public @Nullable Entry<T> findEntry(@Nullable String key) {
        if (key == null || key.isBlank()) return null;
        List<Entry<T>> bucket = byKey.get(normalizeKey(key));
        return (bucket == null || bucket.isEmpty()) ? null : bucket.getFirst();
    }

    public boolean contains(@Nullable String key) {
        return findEntry(key) != null;
    }

    /** Resolves an alias or primary key to its canonical registered primary key, or {@code null}. */
    public @Nullable String primaryKeyOf(@Nullable String keyOrAlias) {
        Entry<T> entry = findEntry(keyOrAlias);
        return entry != null ? entry.primaryKey() : null;
    }

    /** Returns active winning entries sorted by lookup precedence (priority desc, newest registration first). */
    public List<Entry<T>> entries() {
        List<Entry<T>> active = new ArrayList<>(byPrimary.size());
        for (List<Entry<T>> bucket : byPrimary.values()) {
            if (!bucket.isEmpty()) active.add(bucket.getFirst());
        }
        active.sort(LOOKUP_ORDER);
        return Collections.unmodifiableList(active);
    }

    /** Returns an immutable snapshot of active values sorted by priority desc then registration order. */
    public List<T> values() {
        long rev = epoch.get();
        ValuesSnapshot<T> cached = valuesSnapshot;
        if (cached != null && cached.epoch() == rev) return cached.values();
        List<Entry<T>> active = new ArrayList<>(byPrimary.size());
        for (List<Entry<T>> bucket : byPrimary.values()) {
            if (!bucket.isEmpty()) active.add(bucket.getFirst());
        }
        active.sort(ITERATION_ORDER);
        List<T> out = new ArrayList<>(active.size());
        for (int i = 0, n = active.size(); i < n; i++) out.add(active.get(i).value());
        List<T> frozen = Collections.unmodifiableList(out);
        valuesSnapshot = new ValuesSnapshot<>(rev, frozen);
        return frozen;
    }

    /** Returns an epoch-cached array of active values without copying on read. */
    public T[] valuesArray(IntFunction<T[]> arrayFactory) {
        long rev = epoch.get();
        ArraySnapshot<T> cached = arraySnapshot;
        if (cached != null && cached.epoch() == rev) return cached.array();
        List<T> list = values();
        T[] arr = list.toArray(arrayFactory);
        arraySnapshot = new ArraySnapshot<>(rev, arr);
        return arr;
    }

    /** Removes all entries registered under {@code primaryKey} (and their aliases), returning true if any existed. */
    public boolean unregister(@Nullable String primaryKey) {
        if (primaryKey == null || primaryKey.isBlank()) return false;
        List<Entry<T>> removed = byPrimary.remove(normalizeKey(primaryKey));
        if (removed == null || removed.isEmpty()) return false;
        for (int i = 0, n = removed.size(); i < n; i++) {
            Entry<T> entry = removed.get(i);
            removeFrom(byKey, entry.primaryKey(), entry.sequence());
            List<String> aliases = entry.aliases();
            for (int j = 0, m = aliases.size(); j < m; j++) removeFrom(byKey, aliases.get(j), entry.sequence());
        }
        bumpEpoch();
        return true;
    }

    public Set<String> primaryKeys() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(byPrimary.keySet()));
    }

    /** Unregisters all entries belonging to {@code owner} and returns the count removed. */
    public int unregisterOwner(@Nullable String owner) {
        if (owner == null || owner.isBlank()) return 0;
        String target = normalizeOwner(owner);
        List<Entry<T>> toRemove = new ArrayList<>();
        for (List<Entry<T>> bucket : byPrimary.values()) {
            for (int i = 0, n = bucket.size(); i < n; i++) {
                Entry<T> entry = bucket.get(i);
                if (target.equals(entry.owner())) toRemove.add(entry);
            }
        }
        for (int i = 0, n = toRemove.size(); i < n; i++) removeEntry(toRemove.get(i));
        return toRemove.size();
    }

    /** Monotonic revision incremented on every registration, unregistration, or external {@link #bumpEpoch()}. */
    public long epoch() { return epoch.get(); }

    public long bumpEpoch() {
        valuesSnapshot = null;
        arraySnapshot = null;
        return epoch.incrementAndGet();
    }

    public int size() { return byPrimary.size(); }
    public boolean isEmpty() { return byPrimary.isEmpty(); }

    public void clear() {
        byKey.clear();
        byPrimary.clear();
        bumpEpoch();
    }

    public static String normalizeKey(String key) {
        Objects.requireNonNull(key, "key");
        String trimmed = key.strip().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) throw new IllegalArgumentException("Registry key must not be blank");
        return trimmed;
    }

    private static List<String> normalizeAliases(String primary, Collection<String> aliases) {
        if (aliases.isEmpty()) return List.of();
        Set<String> set = new LinkedHashSet<>(aliases.size());
        for (String alias : aliases) {
            if (alias == null || alias.isBlank()) continue;
            String norm = normalizeKey(alias);
            if (!norm.equals(primary)) set.add(norm);
        }
        return List.copyOf(set);
    }

    private void insertInto(ConcurrentHashMap<String, List<Entry<T>>> map, String key, Entry<T> entry) {
        map.compute(key, (_, existing) -> {
            List<Entry<T>> next = existing == null ? new ArrayList<>(2) : new ArrayList<>(existing.size() + 1);
            if (existing != null) next.addAll(existing);
            next.add(entry);
            next.sort(LOOKUP_ORDER);
            return List.copyOf(next);
        });
    }

    private void removeEntry(Entry<T> target) {
        removeFrom(byPrimary, target.primaryKey(), target.sequence());
        removeFrom(byKey, target.primaryKey(), target.sequence());
        List<String> aliases = target.aliases();
        for (int i = 0, n = aliases.size(); i < n; i++) {
            removeFrom(byKey, aliases.get(i), target.sequence());
        }
        bumpEpoch();
    }

    private void removeFrom(ConcurrentHashMap<String, List<Entry<T>>> map, String key, long seq) {
        map.computeIfPresent(key, (_, existing) -> {
            List<Entry<T>> next = new ArrayList<>(existing.size());
            for (int i = 0, n = existing.size(); i < n; i++) {
                Entry<T> e = existing.get(i);
                if (e.sequence() != seq) next.add(e);
            }
            return next.isEmpty() ? null : List.copyOf(next);
        });
    }

    private static String normalizeOwner(@Nullable String owner) {
        return (owner == null || owner.isBlank()) ? "aether" : owner.strip().toLowerCase(Locale.ROOT);
    }
}
