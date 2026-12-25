package com.aether.engine.world.chunk;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Instance-scoped allocator assigning compact array slot indices for {@link ChunkKey}s and
 * tracking active key descriptors for ordered chunk lifecycle dispatch and teardown.
 */
@ThreadSafe
public final class ChunkKeyRegistry {

    private static final ChunkKey<?>[] EMPTY_KEYS = new ChunkKey<?>[0];

    private final Consumer<ChunkKey<?>> onKeyUnregistered;
    private final Map<AssetKey, ChunkKey<?>> byId = new LinkedHashMap<>();
    private int nextSlot;
    private volatile ChunkKey<?>[] snapshot = EMPTY_KEYS;

    ChunkKeyRegistry(Consumer<ChunkKey<?>> onKeyUnregistered) {
        this.onKeyUnregistered = Objects.requireNonNull(onKeyUnregistered, "onKeyUnregistered");
    }

    public <T> ChunkKey<T> register(
            String id,
            @Nullable Supplier<T> factory,
            @Nullable Consumer<T> onActivate,
            @Nullable Consumer<T> onDeactivate,
            @Nullable Consumer<T> onUnload
    ) {
        return register(AssetKey.parse(id), factory, onActivate, onDeactivate, onUnload, false);
    }

    public <T> ChunkKey<T> register(
            AssetKey id,
            @Nullable Supplier<T> factory,
            @Nullable Consumer<T> onActivate,
            @Nullable Consumer<T> onDeactivate,
            @Nullable Consumer<T> onUnload
    ) {
        return register(id, factory, onActivate, onDeactivate, onUnload, false);
    }

    public <T> ChunkKey<T> register(
            String id,
            @Nullable Supplier<T> factory,
            @Nullable Consumer<T> onActivate,
            @Nullable Consumer<T> onDeactivate,
            @Nullable Consumer<T> onUnload,
            boolean persistAcrossUnload
    ) {
        return register(AssetKey.parse(id), factory, onActivate, onDeactivate, onUnload, persistAcrossUnload);
    }

    public synchronized <T> ChunkKey<T> register(
            AssetKey id,
            @Nullable Supplier<T> factory,
            @Nullable Consumer<T> onActivate,
            @Nullable Consumer<T> onDeactivate,
            @Nullable Consumer<T> onUnload,
            boolean persistAcrossUnload
    ) {
        Objects.requireNonNull(id, "id");
        if (byId.containsKey(id)) {
            throw new IllegalStateException("ChunkKey already registered: " + id);
        }
        ChunkKey<T> key = new ChunkKey<>(nextSlot++, id, factory, onActivate, onDeactivate, onUnload, persistAcrossUnload);
        byId.put(id, key);
        rebuildSnapshotLocked();
        return key;
    }

    /** Registers a chunk key owned by {@code scope}, detaching its slot from all chunks on close. */
    public <T> ChunkKey<T> register(
            String id,
            @Nullable Supplier<T> factory,
            @Nullable Consumer<T> onActivate,
            @Nullable Consumer<T> onDeactivate,
            @Nullable Consumer<T> onUnload,
            boolean persistAcrossUnload,
            ResourceScope scope
    ) {
        return register(AssetKey.parse(id), factory, onActivate, onDeactivate, onUnload, persistAcrossUnload, scope);
    }

    public <T> ChunkKey<T> register(
            AssetKey id,
            @Nullable Supplier<T> factory,
            @Nullable Consumer<T> onActivate,
            @Nullable Consumer<T> onDeactivate,
            @Nullable Consumer<T> onUnload,
            boolean persistAcrossUnload,
            ResourceScope scope
    ) {
        Objects.requireNonNull(scope, "scope");
        ChunkKey<T> key = register(id, factory, onActivate, onDeactivate, onUnload, persistAcrossUnload);
        AtomicBoolean closed = new AtomicBoolean();
        scope.onClose(() -> {
            if (closed.compareAndSet(false, true)) {
                unregister(key);
            }
        });
        return key;
    }

    public synchronized void unregister(ChunkKey<?> key) {
        Objects.requireNonNull(key, "key");
        if (!byId.remove(key.id(), key)) {
            return;
        }
        rebuildSnapshotLocked();
        onKeyUnregistered.accept(key);
    }

    @SuppressWarnings("unchecked")
    public <T> @Nullable ChunkKey<T> find(AssetKey id) {
        synchronized (this) {
            return (ChunkKey<T>) byId.get(id);
        }
    }

    public int size() {
        return snapshot.length;
    }

    ChunkKey<?>[] snapshot() {
        return snapshot;
    }

    synchronized void clear() {
        byId.clear();
        snapshot = EMPTY_KEYS;
    }

    private void rebuildSnapshotLocked() {
        snapshot = byId.values().toArray(EMPTY_KEYS);
    }
}
