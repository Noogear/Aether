package com.aether.engine.internal;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.AssetKey;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * Shared instance-scoped allocator issuing compact sequential slot indices keyed by {@link AssetKey}
 * with copy-on-write snapshot iteration and optional {@link ResourceScope}-bound unregistration.
 *
 * @param <K> key descriptor type
 */
@ThreadSafe
public final class SlotKeyRegistry<K> {

    private final String label;
    private final K[] emptySnapshot;
    private final Consumer<K> onUnregistered;
    private final Map<AssetKey, K> byId = new LinkedHashMap<>();
    private int nextSlot;
    private volatile K[] snapshot;

    public SlotKeyRegistry(String label, K[] emptySnapshot, Consumer<K> onUnregistered) {
        this.label = Objects.requireNonNull(label, "label");
        this.emptySnapshot = Objects.requireNonNull(emptySnapshot, "emptySnapshot");
        this.onUnregistered = Objects.requireNonNull(onUnregistered, "onUnregistered");
        this.snapshot = emptySnapshot;
    }

    public synchronized K register(AssetKey id, IntFunction<K> factory) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(factory, "factory");
        if (byId.containsKey(id)) {
            throw new IllegalStateException(label + " already registered: " + id);
        }
        K key = Objects.requireNonNull(factory.apply(nextSlot++), "factory returned null");
        byId.put(id, key);
        rebuildSnapshotLocked();
        return key;
    }

    public K register(AssetKey id, IntFunction<K> factory, ResourceScope scope) {
        Objects.requireNonNull(scope, "scope");
        K key = register(id, factory);
        AtomicBoolean closed = new AtomicBoolean();
        scope.onClose(() -> {
            if (closed.compareAndSet(false, true)) {
                unregister(id, key);
            }
        });
        return key;
    }

    public void unregister(AssetKey id, K key) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(key, "key");
        boolean removed;
        synchronized (this) {
            removed = byId.remove(id, key);
            if (removed) {
                rebuildSnapshotLocked();
            }
        }
        if (removed) {
            onUnregistered.accept(key);
        }
    }

    public int size() {
        return snapshot.length;
    }

    public K[] snapshot() {
        return snapshot;
    }

    public synchronized void clear() {
        byId.clear();
        snapshot = emptySnapshot;
    }

    private void rebuildSnapshotLocked() {
        snapshot = byId.isEmpty() ? emptySnapshot : byId.values().toArray(emptySnapshot);
    }
}
