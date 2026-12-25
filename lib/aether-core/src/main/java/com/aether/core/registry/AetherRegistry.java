package com.aether.core.registry;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.kernel.ResourceScope.Registration;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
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
 * Thread-safe namespaced registry supporting aliases, priority override with fallback,
 * owner-scoped cleanup, compact raw ID lookup, and in-place rebindable {@link Holder.Reference}s.
 *
 * @param <T> registered value type
 */
@ThreadSafe
public final class AetherRegistry<T> {

    public static final int DEFAULT_PRIORITY = 0;
    private static final int MAX_SAMPLE_KEYS = 8;

    /** Immutable registration entry exposing canonical key, aliases, owner, priority, and sequence. */
    public record Entry<T>(
            AssetKey primaryKey,
            List<AssetKey> aliases,
            T value,
            String owner,
            int priority,
            long sequence
    ) {
        public Entry {
            Objects.requireNonNull(primaryKey, "primaryKey");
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

    private final RegistryKey<T> registryKey;
    private final ConcurrentHashMap<AssetKey, List<Entry<T>>> byKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<AssetKey, List<Entry<T>>> byPrimary = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<AssetKey, Holder.Reference<T>> holders = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<AssetKey, Integer> rawIds = new ConcurrentHashMap<>();
    private final Object rawIdLock = new Object();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicLong epoch = new AtomicLong();
    private int nextRawId;
    private volatile @Nullable Object[] byRawIdArray = new Object[0];
    private volatile @Nullable ValuesSnapshot<T> valuesSnapshot;
    private volatile @Nullable ArraySnapshot<T> arraySnapshot;

    public AetherRegistry(RegistryKey<T> registryKey) {
        this.registryKey = Objects.requireNonNull(registryKey, "registryKey");
    }

    /** Creates a standalone registry not attached to a {@link RegistryHub}. */
    @SuppressWarnings("unchecked")
    public static <T> AetherRegistry<T> create(String path) {
        return new AetherRegistry<>(RegistryKey.of(AssetKey.aether(path), (Class<T>) Object.class));
    }

    public RegistryKey<T> key() { return registryKey; }

    public Registration register(AssetKey primaryKey, T value) {
        return register(primaryKey, value, AssetKey.DEFAULT_NAMESPACE, DEFAULT_PRIORITY, List.of());
    }

    public Registration register(String primaryKey, T value) {
        return register(AssetKey.parse(primaryKey), value);
    }

    public Registration register(AssetKey primaryKey, T value, ResourceScope scope) {
        Objects.requireNonNull(scope, "scope");
        return scope.own(register(primaryKey, value));
    }

    public Registration register(String primaryKey, T value, ResourceScope scope) {
        return register(AssetKey.parse(primaryKey), value, scope);
    }

    public Registration register(
            String primaryKey, T value, String owner, int priority, Collection<String> aliases
    ) {
        return register(AssetKey.parse(primaryKey), value, owner, priority, parseAliases(aliases));
    }

    public Registration registerScoped(
            AssetKey primaryKey, T value, String owner, int priority, Collection<AssetKey> aliases, ResourceScope scope
    ) {
        Objects.requireNonNull(scope, "scope");
        return scope.own(register(primaryKey, value, owner, priority, aliases));
    }

    public Registration register(
            AssetKey primaryKey, T value, String owner, int priority, Collection<AssetKey> aliases
    ) {
        Objects.requireNonNull(primaryKey, "primaryKey");
        List<AssetKey> normAliases = normalizeAliases(primaryKey, aliases);
        Entry<T> entry = new Entry<>(primaryKey, normAliases, value, owner, priority, sequence.incrementAndGet());
        synchronized (rawIdLock) {
            insertInto(byPrimary, primaryKey, entry);
            insertInto(byKey, primaryKey, entry);
            for (int i = 0, n = normAliases.size(); i < n; i++) insertInto(byKey, normAliases.get(i), entry);
            reconcilePrimaryLocked(primaryKey);
            bumpEpoch();
        }
        AtomicBoolean closed = new AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) removeEntry(entry);
        };
    }

    public @Nullable T find(@Nullable AssetKey key) {
        Entry<T> entry = findEntry(key);
        return entry != null ? entry.value() : null;
    }

    public @Nullable T find(@Nullable String key) {
        return find(AssetKey.tryParse(key));
    }

    public T require(AssetKey key) {
        T found = find(key);
        if (found == null) throw new NoSuchElementException("No registered entry for key: " + key);
        return found;
    }

    public T require(String key) {
        return require(AssetKey.parse(key));
    }

    public @Nullable Entry<T> findEntry(@Nullable AssetKey key) {
        if (key == null) return null;
        List<Entry<T>> bucket = byKey.get(key);
        return (bucket == null || bucket.isEmpty()) ? null : bucket.getFirst();
    }

    public @Nullable Entry<T> findEntry(@Nullable String key) {
        return findEntry(AssetKey.tryParse(key));
    }

    /** Returns or allocates a stable {@link Holder.Reference} that binds when {@code key} is registered. */
    public Holder.Reference<T> holder(AssetKey key) {
        Objects.requireNonNull(key, "key");
        Holder.Reference<T> existing = holders.get(key);
        if (existing != null) return existing;
        synchronized (rawIdLock) {
            Holder.Reference<T> ref = holders.computeIfAbsent(key, Holder.Reference::new);
            reconcilePrimaryLocked(key);
            return ref;
        }
    }

    public Holder.Reference<T> holder(String key) {
        return holder(AssetKey.parse(key));
    }

    /** Returns a bound {@link Holder.Reference} for {@code key}, or {@code null} when absent/unbound. */
    public Holder.@Nullable Reference<T> findHolder(@Nullable AssetKey key) {
        Entry<T> entry = findEntry(key);
        if (entry == null) return null;
        return holder(entry.primaryKey());
    }

    public Holder.@Nullable Reference<T> findHolder(@Nullable String key) {
        return findHolder(AssetKey.tryParse(key));
    }

    /** Lock-free array lookup by compact raw ID, returning {@code null} when out of bounds or unbound. */
    @SuppressWarnings("unchecked")
    public @Nullable T getByRawId(int rawId) {
        Object[] snapshot = byRawIdArray;
        if (rawId < 0 || rawId >= snapshot.length) return null;
        return (T) snapshot[rawId];
    }

    public int rawIdOf(@Nullable AssetKey key) {
        Entry<T> entry = findEntry(key);
        if (entry == null) return -1;
        Integer id = rawIds.get(entry.primaryKey());
        return id != null ? id : -1;
    }

    public int rawIdOf(@Nullable String key) {
        return rawIdOf(AssetKey.tryParse(key));
    }

    public boolean contains(@Nullable AssetKey key) { return findEntry(key) != null; }
    public boolean contains(@Nullable String key) { return findEntry(key) != null; }

    public @Nullable AssetKey primaryKeyOf(@Nullable AssetKey keyOrAlias) {
        Entry<T> entry = findEntry(keyOrAlias);
        return entry != null ? entry.primaryKey() : null;
    }

    public @Nullable String primaryKeyOf(@Nullable String keyOrAlias) {
        AssetKey key = primaryKeyOf(AssetKey.tryParse(keyOrAlias));
        return key != null ? key.shortKey() : null;
    }

    public List<Entry<T>> entries() {
        List<Entry<T>> active = new ArrayList<>(byPrimary.size());
        for (List<Entry<T>> bucket : byPrimary.values()) {
            if (!bucket.isEmpty()) active.add(bucket.getFirst());
        }
        active.sort(LOOKUP_ORDER);
        return Collections.unmodifiableList(active);
    }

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

    public T[] valuesArray(IntFunction<T[]> arrayFactory) {
        long rev = epoch.get();
        ArraySnapshot<T> cached = arraySnapshot;
        if (cached != null && cached.epoch() == rev) return cached.array();
        T[] arr = values().toArray(arrayFactory);
        arraySnapshot = new ArraySnapshot<>(rev, arr);
        return arr;
    }

    public Set<AssetKey> primaryKeys() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(byPrimary.keySet()));
    }

    public Set<String> primaryKeyPaths() {
        Set<String> out = new LinkedHashSet<>(byPrimary.size());
        for (AssetKey key : byPrimary.keySet()) out.add(key.shortKey());
        return Collections.unmodifiableSet(out);
    }

    public boolean unregister(@Nullable AssetKey primaryKey) {
        if (primaryKey == null) return false;
        synchronized (rawIdLock) {
            List<Entry<T>> removed = byPrimary.remove(primaryKey);
            if (removed == null || removed.isEmpty()) return false;
            for (int i = 0, n = removed.size(); i < n; i++) removeFromKeyIndex(removed.get(i));
            reconcilePrimaryLocked(primaryKey);
            bumpEpoch();
        }
        return true;
    }

    public boolean unregister(@Nullable String primaryKey) {
        return unregister(AssetKey.tryParse(primaryKey));
    }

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

    public long epoch() { return epoch.get(); }

    public long bumpEpoch() {
        valuesSnapshot = null;
        arraySnapshot = null;
        return epoch.incrementAndGet();
    }

    public int size() { return byPrimary.size(); }
    public int holderCount() { return holders.size(); }
    public boolean isEmpty() { return byPrimary.isEmpty(); }

    public RegistrySnapshot snapshot() {
        List<AssetKey> sorted = new ArrayList<>(byPrimary.keySet());
        sorted.sort(Comparator.naturalOrder());
        int sampleCount = Math.min(MAX_SAMPLE_KEYS, sorted.size());
        List<String> samples = new ArrayList<>(sampleCount);
        for (int i = 0; i < sampleCount; i++) samples.add(sorted.get(i).asString());
        return new RegistrySnapshot(registryKey.id(), sorted.size(), holders.size(), epoch.get(), samples);
    }

    public void clear() {
        synchronized (rawIdLock) {
            byKey.clear();
            byPrimary.clear();
            for (Holder.Reference<T> ref : holders.values()) ref.unbind();
            rawIds.clear();
            nextRawId = 0;
            byRawIdArray = new Object[0];
            bumpEpoch();
        }
    }

    private void removeEntry(Entry<T> target) {
        synchronized (rawIdLock) {
            removeFrom(byPrimary, target.primaryKey(), target.sequence());
            removeFromKeyIndex(target);
            reconcilePrimaryLocked(target.primaryKey());
            bumpEpoch();
        }
    }

    private void removeFromKeyIndex(Entry<T> entry) {
        removeFrom(byKey, entry.primaryKey(), entry.sequence());
        List<AssetKey> aliases = entry.aliases();
        for (int i = 0, n = aliases.size(); i < n; i++) removeFrom(byKey, aliases.get(i), entry.sequence());
    }

    private void reconcilePrimaryLocked(AssetKey primaryKey) {
        List<Entry<T>> bucket = byPrimary.get(primaryKey);
        Entry<T> winner = (bucket == null || bucket.isEmpty()) ? null : bucket.getFirst();
        Holder.Reference<T> ref = holders.get(primaryKey);
        if (winner == null) {
            if (ref != null) ref.unbind();
            Integer existingId = rawIds.get(primaryKey);
            if (existingId != null && existingId < byRawIdArray.length) {
                Object[] copy = byRawIdArray.clone();
                copy[existingId] = null;
                byRawIdArray = copy;
            }
            return;
        }
        int id = ensureRawIdLocked(primaryKey);
        setRawIdSlotLocked(id, winner.value());
        if (ref != null) ref.rebind(winner.value(), id);
    }

    private int ensureRawIdLocked(AssetKey primaryKey) {
        Integer existing = rawIds.get(primaryKey);
        if (existing != null) return existing;
        int id = nextRawId++;
        rawIds.put(primaryKey, id);
        return id;
    }

    private void setRawIdSlotLocked(int id, T value) {
        Object[] arr = byRawIdArray;
        int nextSize = id >= arr.length ? Math.max(id + 1, Math.max(8, arr.length * 2)) : arr.length;
        Object[] copy = Arrays.copyOf(arr, nextSize);
        copy[id] = value;
        byRawIdArray = copy;
    }

    private static List<AssetKey> parseAliases(Collection<String> aliases) {
        if (aliases.isEmpty()) return List.of();
        List<AssetKey> out = new ArrayList<>(aliases.size());
        for (String alias : aliases) {
            if (alias == null || alias.isBlank()) continue;
            out.add(AssetKey.parse(alias));
        }
        return out;
    }

    private static List<AssetKey> normalizeAliases(AssetKey primary, Collection<AssetKey> aliases) {
        if (aliases.isEmpty()) return List.of();
        Set<AssetKey> set = new LinkedHashSet<>(aliases.size());
        for (AssetKey alias : aliases) {
            if (alias != null && !alias.equals(primary)) set.add(alias);
        }
        return List.copyOf(set);
    }

    private void insertInto(ConcurrentHashMap<AssetKey, List<Entry<T>>> map, AssetKey key, Entry<T> entry) {
        map.compute(key, (_, existing) -> {
            List<Entry<T>> next = existing == null ? new ArrayList<>(2) : new ArrayList<>(existing.size() + 1);
            if (existing != null) next.addAll(existing);
            next.add(entry);
            next.sort(LOOKUP_ORDER);
            return List.copyOf(next);
        });
    }

    private void removeFrom(ConcurrentHashMap<AssetKey, List<Entry<T>>> map, AssetKey key, long seq) {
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
        return (owner == null || owner.isBlank()) ? AssetKey.DEFAULT_NAMESPACE : owner.strip().toLowerCase(Locale.ROOT);
    }
}
