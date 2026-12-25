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
 * Thread-safe namespaced registry supporting aliases, priority override with fallback,
 * owner-scoped cleanup, and in-place rebindable {@link Holder}s.
 *
 * @param <T> registered value type
 */
@ThreadSafe
public final class AetherRegistry<T> {

    public static final int DEFAULT_PRIORITY = 0;
    private static final int MAX_SAMPLE_KEYS = 8;

    /** Immutable registration entry exposing canonical key, aliases, owner, priority, and sequence. */
    public static final class Entry<T> {
        private final AssetKey primaryKey;
        private final List<AssetKey> aliases;
        private final T value;
        private final String owner;
        private final int priority;
        private final long sequence;

        private Entry(
                AssetKey primaryKey,
                List<AssetKey> aliases,
                T value,
                String owner,
                int priority,
                long sequence
        ) {
            this.primaryKey = primaryKey;
            this.aliases = aliases;
            this.value = value;
            this.owner = owner;
            this.priority = priority;
            this.sequence = sequence;
        }

        public AssetKey primaryKey() { return primaryKey; }
        public List<AssetKey> aliases() { return aliases; }
        public T value() { return value; }
        public String owner() { return owner; }
        public int priority() { return priority; }
        public long sequence() { return sequence; }

        @Override
        public boolean equals(@Nullable Object other) {
            return this == other || (other instanceof Entry<?> e
                    && priority == e.priority
                    && sequence == e.sequence
                    && primaryKey.equals(e.primaryKey)
                    && aliases.equals(e.aliases)
                    && value.equals(e.value)
                    && owner.equals(e.owner));
        }

        @Override
        public int hashCode() {
            return Objects.hash(primaryKey, aliases, value, owner, priority, sequence);
        }

        @Override
        public String toString() {
            return "Entry[primaryKey=" + primaryKey + ", owner=" + owner + ", priority=" + priority + "]";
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
    private final ConcurrentHashMap<AssetKey, Holder<T>> holders = new ConcurrentHashMap<>();
    private final Object lock = new Object();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicLong epoch = new AtomicLong();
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
        return registerTrusted(
                Objects.requireNonNull(primaryKey, "primaryKey"),
                value,
                AssetKey.DEFAULT_NAMESPACE,
                DEFAULT_PRIORITY,
                List.of()
        );
    }

    public Registration register(String primaryKey, T value) {
        return registerTrusted(
                AssetKey.parse(primaryKey),
                value,
                AssetKey.DEFAULT_NAMESPACE,
                DEFAULT_PRIORITY,
                List.of()
        );
    }

    public Registration register(
            String primaryKey, T value, String owner, int priority, Collection<String> aliases
    ) {
        AssetKey primary = AssetKey.parse(primaryKey);
        return registerTrusted(
                primary,
                value,
                normalizeOwner(owner),
                priority,
                parseAndNormalizeAliases(primary, aliases)
        );
    }

    public Registration register(
            AssetKey primaryKey, T value, String owner, int priority, Collection<AssetKey> aliases
    ) {
        Objects.requireNonNull(primaryKey, "primaryKey");
        return registerTrusted(
                primaryKey,
                value,
                normalizeOwner(owner),
                priority,
                normalizeAliases(primaryKey, aliases)
        );
    }

    private Registration registerTrusted(
            AssetKey primaryKey, T value, String owner, int priority, List<AssetKey> normAliases
    ) {
        Objects.requireNonNull(value, "value");
        Entry<T> entry = new Entry<>(primaryKey, normAliases, value, owner, priority, sequence.incrementAndGet());
        synchronized (lock) {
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

    public @Nullable T find(AssetKey key) {
        Entry<T> entry = findEntry(Objects.requireNonNull(key, "key"));
        return entry != null ? entry.value() : null;
    }

    public @Nullable T find(String key) {
        AssetKey parsed = AssetKey.tryParse(Objects.requireNonNull(key, "key"));
        Entry<T> entry = parsed != null ? findEntry(parsed) : null;
        return entry != null ? entry.value() : null;
    }

    public T require(AssetKey key) {
        return requireTrusted(Objects.requireNonNull(key, "key"));
    }

    public T require(String key) {
        return requireTrusted(AssetKey.parse(key));
    }

    private T requireTrusted(AssetKey key) {
        Entry<T> entry = findEntry(key);
        if (entry == null) throw new NoSuchElementException("No registered entry for key: " + key);
        return entry.value();
    }

    private @Nullable Entry<T> findEntry(AssetKey key) {
        List<Entry<T>> bucket = byKey.get(key);
        return bucket == null ? null : bucket.getFirst();
    }

    /** Returns or allocates a stable {@link Holder} that binds when {@code key} is registered. */
    public Holder<T> holder(AssetKey key) {
        return holderTrusted(Objects.requireNonNull(key, "key"));
    }

    public Holder<T> holder(String key) {
        return holderTrusted(AssetKey.parse(key));
    }

    private Holder<T> holderTrusted(AssetKey key) {
        Holder<T> existing = holders.get(key);
        if (existing != null) return existing;
        synchronized (lock) {
            Holder<T> ref = holders.computeIfAbsent(key, Holder::new);
            reconcilePrimaryLocked(key);
            return ref;
        }
    }

    /** Returns a bound {@link Holder} for {@code key}, or {@code null} when absent/unbound. */
    public @Nullable Holder<T> findHolder(AssetKey key) {
        Entry<T> entry = findEntry(Objects.requireNonNull(key, "key"));
        return entry != null ? holderTrusted(entry.primaryKey()) : null;
    }

    public @Nullable Holder<T> findHolder(String key) {
        AssetKey parsed = AssetKey.tryParse(Objects.requireNonNull(key, "key"));
        Entry<T> entry = parsed != null ? findEntry(parsed) : null;
        return entry != null ? holderTrusted(entry.primaryKey()) : null;
    }

    public boolean contains(AssetKey key) { return findEntry(Objects.requireNonNull(key, "key")) != null; }

    public boolean contains(String key) {
        AssetKey parsed = AssetKey.tryParse(Objects.requireNonNull(key, "key"));
        return parsed != null && findEntry(parsed) != null;
    }

    public @Nullable AssetKey primaryKeyOf(AssetKey keyOrAlias) {
        Entry<T> entry = findEntry(Objects.requireNonNull(keyOrAlias, "keyOrAlias"));
        return entry != null ? entry.primaryKey() : null;
    }

    public @Nullable String primaryKeyOf(String keyOrAlias) {
        AssetKey parsed = AssetKey.tryParse(Objects.requireNonNull(keyOrAlias, "keyOrAlias"));
        Entry<T> entry = parsed != null ? findEntry(parsed) : null;
        return entry != null ? entry.primaryKey().shortKey() : null;
    }

    public List<Entry<T>> entries() {
        List<Entry<T>> active = new ArrayList<>(byPrimary.size());
        for (List<Entry<T>> bucket : byPrimary.values()) {
            active.add(bucket.getFirst());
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
            active.add(bucket.getFirst());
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

    public Set<String> primaryKeyPaths() {
        Set<String> out = new LinkedHashSet<>(byPrimary.size());
        for (AssetKey key : byPrimary.keySet()) out.add(key.shortKey());
        return Collections.unmodifiableSet(out);
    }

    public boolean unregister(AssetKey primaryKey) {
        return unregisterTrusted(Objects.requireNonNull(primaryKey, "primaryKey"));
    }

    public boolean unregister(String primaryKey) {
        AssetKey parsed = AssetKey.tryParse(Objects.requireNonNull(primaryKey, "primaryKey"));
        return parsed != null && unregisterTrusted(parsed);
    }

    private boolean unregisterTrusted(AssetKey primaryKey) {
        synchronized (lock) {
            List<Entry<T>> removed = byPrimary.remove(primaryKey);
            if (removed == null) return false;
            for (int i = 0, n = removed.size(); i < n; i++) removeFromKeyIndex(removed.get(i));
            reconcilePrimaryLocked(primaryKey);
            bumpEpoch();
        }
        return true;
    }

    public int unregisterOwner(String owner) {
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
    public int size() { return byPrimary.size(); }

    public RegistrySnapshot snapshot() {
        List<AssetKey> sorted = new ArrayList<>(byPrimary.keySet());
        sorted.sort(Comparator.naturalOrder());
        int sampleCount = Math.min(MAX_SAMPLE_KEYS, sorted.size());
        List<String> samples = new ArrayList<>(sampleCount);
        for (int i = 0; i < sampleCount; i++) samples.add(sorted.get(i).asString());
        return new RegistrySnapshot(registryKey.id(), sorted.size(), holders.size(), epoch.get(), samples);
    }

    public void clear() {
        synchronized (lock) {
            byKey.clear();
            byPrimary.clear();
            for (Holder<T> ref : holders.values()) ref.unbind();
            bumpEpoch();
        }
    }

    private void bumpEpoch() {
        valuesSnapshot = null;
        arraySnapshot = null;
        epoch.incrementAndGet();
    }

    private void removeEntry(Entry<T> target) {
        synchronized (lock) {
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
        Entry<T> winner = bucket == null ? null : bucket.getFirst();
        Holder<T> ref = holders.get(primaryKey);
        if (ref == null) return;
        if (winner == null) ref.unbind();
        else ref.rebind(winner.value());
    }

    private static List<AssetKey> parseAndNormalizeAliases(AssetKey primary, Collection<String> aliases) {
        Objects.requireNonNull(aliases, "aliases");
        if (aliases.isEmpty()) return List.of();
        Set<AssetKey> set = new LinkedHashSet<>(aliases.size());
        for (String alias : aliases) {
            AssetKey parsed = AssetKey.parse(alias);
            if (!parsed.equals(primary)) set.add(parsed);
        }
        return List.copyOf(set);
    }

    private static List<AssetKey> normalizeAliases(AssetKey primary, Collection<AssetKey> aliases) {
        Objects.requireNonNull(aliases, "aliases");
        if (aliases.isEmpty()) return List.of();
        Set<AssetKey> set = new LinkedHashSet<>(aliases.size());
        for (AssetKey alias : aliases) {
            Objects.requireNonNull(alias, "alias");
            if (!alias.equals(primary)) set.add(alias);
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

    private static String normalizeOwner(String owner) {
        Objects.requireNonNull(owner, "owner");
        String trimmed = owner.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Registry owner must not be blank");
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }
}
