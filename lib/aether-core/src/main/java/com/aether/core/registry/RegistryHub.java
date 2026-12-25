package com.aether.core.registry;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Instance-scoped meta-registry owning all {@link AetherRegistry} instances for a host runtime.
 */
@ThreadSafe
public final class RegistryHub implements AutoCloseable {

    private final ConcurrentHashMap<AssetKey, AetherRegistry<?>> registries = new ConcurrentHashMap<>();
    private final Set<AssetKey> attachedKeys = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /** Attaches an existing externally owned live registry under {@code key} so {@link #close()} does not clear it. */
    @SuppressWarnings("unchecked")
    public <T> AetherRegistry<T> attach(RegistryKey<T> key, AetherRegistry<T> external) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(external, "external");
        verifyElementType(external, key);
        AetherRegistry<?> existing = registries.get(key.id());
        if (existing != null && existing != external) {
            verifyElementType(existing, key);
            if (existing.size() > 0) {
                throw new IllegalStateException("Cannot replace non-empty registry: " + key.id());
            }
        }
        registries.put(key.id(), external);
        attachedKeys.add(key.id());
        return external;
    }

    /** Returns an existing registry for {@code key} or creates one if absent. */
    @SuppressWarnings("unchecked")
    public <T> AetherRegistry<T> getOrCreate(RegistryKey<T> key) {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        AetherRegistry<?> existing = registries.computeIfAbsent(key.id(), _ -> new AetherRegistry<>(key));
        verifyElementType(existing, key);
        return (AetherRegistry<T>) existing;
    }

    /** Returns the registry for {@code key}, throwing when absent. */
    public <T> AetherRegistry<T> registry(RegistryKey<T> key) {
        AetherRegistry<T> found = find(key);
        if (found == null) {
            throw new IllegalStateException("Missing registry: " + key.id());
        }
        return found;
    }

    @SuppressWarnings("unchecked")
    public <T> @Nullable AetherRegistry<T> find(RegistryKey<T> key) {
        Objects.requireNonNull(key, "key");
        AetherRegistry<?> existing = registries.get(key.id());
        if (existing == null) {
            return null;
        }
        verifyElementType(existing, key);
        return (AetherRegistry<T>) existing;
    }

    public int size() {
        return registries.size();
    }

    /** Removes all entries owned by {@code owner} across every registry in this hub. */
    public int unregisterOwner(String owner) {
        int removed = 0;
        for (AetherRegistry<?> registry : registries.values()) {
            removed += registry.unregisterOwner(owner);
        }
        return removed;
    }

    /** Returns inspection snapshots of all registries sorted by canonical ID. */
    public List<RegistrySnapshot> inspectAll() {
        List<RegistrySnapshot> snapshots = new ArrayList<>(registries.size());
        for (AetherRegistry<?> registry : registries.values()) {
            snapshots.add(registry.snapshot());
        }
        snapshots.sort(Comparator.comparing(RegistrySnapshot::id));
        return List.copyOf(snapshots);
    }

    @Override
    public void close() {
        closed = true;
        for (var entry : registries.entrySet()) {
            if (!attachedKeys.contains(entry.getKey())) {
                entry.getValue().clear();
            }
        }
        registries.clear();
        attachedKeys.clear();
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("RegistryHub is closed");
        }
    }

    private static <T> void verifyElementType(AetherRegistry<?> existing, RegistryKey<T> requested) {
        Class<?> actual = existing.key().elementType();
        if (!actual.equals(requested.elementType())) {
            throw new IllegalStateException(
                    "Registry type mismatch for " + requested.id()
                            + ": expected " + requested.elementType().getName()
                            + ", found " + actual.getName()
            );
        }
    }
}
