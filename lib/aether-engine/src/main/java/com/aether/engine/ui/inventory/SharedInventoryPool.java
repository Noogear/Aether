package com.aether.engine.ui.inventory;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Keyed pool of live multi-viewer {@link SharedVirtualInventory} instances with atomic
 * anti-dupe {@link #invalidateAndFreeze} teardown.
 *
 * @param <K> stable domain key (e.g. chest ID, minion UUID, island ID)
 */
@ThreadSafe
public final class SharedInventoryPool<K> implements AutoCloseable {

    private final ConcurrentHashMap<K, SharedVirtualInventory> pool = new ConcurrentHashMap<>();

    public SharedVirtualInventory getOrCreate(K key, Function<K, SharedVirtualInventory> factory) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(factory, "factory");
        return pool.compute(key, (k, existing) -> (existing != null && !existing.isFrozen()) ? existing : factory.apply(k));
    }

    public @Nullable SharedVirtualInventory find(K key) {
        SharedVirtualInventory inv = pool.get(Objects.requireNonNull(key, "key"));
        return (inv == null || inv.isFrozen()) ? null : inv;
    }

    public boolean invalidateAndFreeze(K key) {
        SharedVirtualInventory removed = pool.remove(Objects.requireNonNull(key, "key"));
        if (removed == null) return false;
        removed.invalidateAndFreeze();
        return true;
    }

    public int size() { return pool.size(); }

    @Override
    public void close() {
        for (K key : pool.keySet()) invalidateAndFreeze(key);
    }
}
