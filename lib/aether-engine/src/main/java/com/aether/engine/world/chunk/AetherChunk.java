package com.aether.engine.world.chunk;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.spatial.PackedPos;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Array-backed per-chunk attachment container bound to chunk activation and unload lifecycle.
 * Reads index directly into a volatile slot array; lifecycle callbacks execute strictly outside locks.
 */
@ThreadSafe
public final class AetherChunk {

    static final int STATE_INACTIVE = 0;
    static final int STATE_ACTIVE = 1;
    static final int STATE_UNLOADED = 2;

    private final UUIDHolder world;
    private final long chunkKey;
    private final AtomicInteger state = new AtomicInteger(STATE_INACTIVE);
    private final AtomicInteger nonNullCount = new AtomicInteger();
    private final Consumer<Throwable> errorHandler;
    private volatile @Nullable Object[] slots;

    private record UUIDHolder(java.util.UUID id) {}

    AetherChunk(java.util.UUID worldId, long chunkKey, int initialCapacity, Consumer<Throwable> errorHandler) {
        this.world = new UUIDHolder(Objects.requireNonNull(worldId, "worldId"));
        this.chunkKey = chunkKey;
        this.slots = new Object[Math.max(4, initialCapacity)];
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
    }

    public java.util.UUID worldId() {
        return world.id();
    }

    public long chunkKey() {
        return chunkKey;
    }

    public int chunkX() {
        return PackedPos.chunkX(chunkKey);
    }

    public int chunkZ() {
        return PackedPos.chunkZ(chunkKey);
    }

    public boolean isActivated() {
        return state.get() == STATE_ACTIVE;
    }

    public boolean isUnloaded() {
        return state.get() == STATE_UNLOADED;
    }

    public boolean isEmpty() {
        return nonNullCount.get() == 0;
    }

    /** Returns the attachment value bound to {@code key}, or {@code null} if absent. */
    @HotPath
    @SuppressWarnings("unchecked")
    public <T> @Nullable T get(ChunkKey<T> key) {
        int slot = key.slot();
        @Nullable Object[] arr = this.slots;
        return slot < arr.length ? (T) arr[slot] : null;
    }

    /** Returns the attachment for {@code key}, lazily creating it via the key's default factory. */
    public <T> T getOrCreate(ChunkKey<T> key) {
        Supplier<T> factory = key.defaultFactory();
        if (factory == null) {
            throw new IllegalStateException("ChunkKey has no default factory: " + key.id());
        }
        return getOrCreate(key, factory);
    }

    /** Returns the attachment for {@code key}, lazily initializing it once under the chunk lock. */
    @SuppressWarnings("unchecked")
    public <T> T getOrCreate(ChunkKey<T> key, Supplier<T> factory) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(factory, "factory");
        T existing = get(key);
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            ensureNotUnloaded();
            int slot = key.slot();
            @Nullable Object[] arr = ensureCapacityLocked(slot);
            Object current = arr[slot];
            if (current != null) {
                return (T) current;
            }
            T created = Objects.requireNonNull(factory.get(), "factory returned null");
            arr[slot] = created;
            nonNullCount.incrementAndGet();
            return created;
        }
    }

    /** Replaces the attachment stored at {@code key} and returns the previous value, if any. */
    @SuppressWarnings("unchecked")
    public <T> @Nullable T set(ChunkKey<T> key, @Nullable T value) {
        Objects.requireNonNull(key, "key");
        Object previous;
        synchronized (this) {
            ensureNotUnloaded();
            int slot = key.slot();
            @Nullable Object[] arr = ensureCapacityLocked(slot);
            previous = arr[slot];
            arr[slot] = value;
            if (previous == null && value != null) {
                nonNullCount.incrementAndGet();
            } else if (previous != null && value == null) {
                nonNullCount.decrementAndGet();
            }
        }
        return (T) previous;
    }

    /** Removes and returns the attachment stored at {@code key}, or {@code null} if absent. */
    public <T> @Nullable T remove(ChunkKey<T> key) {
        return set(key, null);
    }

    void activate(ChunkKey<?>[] keys) {
        if (!state.compareAndSet(STATE_INACTIVE, STATE_ACTIVE)) {
            return;
        }
        @Nullable Object[] snapshot = this.slots;
        for (int i = 0; i < keys.length; i++) {
            ChunkKey<?> key = keys[i];
            int slot = key.slot();
            Object val = slot < snapshot.length ? snapshot[slot] : null;
            if (val != null) {
                key.fireActivate(val, errorHandler);
            }
        }
    }

    boolean deactivateAndPrune(ChunkKey<?>[] keys) {
        boolean wasActive = state.compareAndSet(STATE_ACTIVE, STATE_INACTIVE);
        if (wasActive) {
            fireDeactivateAll(keys);
        }
        Object[] prunedValues = null;
        ChunkKey<?>[] prunedKeys = null;
        int prunedCount = 0;
        boolean retired;
        synchronized (this) {
            @Nullable Object[] arr = this.slots;
            int len = keys.length;
            prunedValues = new Object[len];
            prunedKeys = new ChunkKey<?>[len];
            for (int i = 0; i < len; i++) {
                ChunkKey<?> key = keys[i];
                int slot = key.slot();
                if (key.persistAcrossUnload() || slot >= arr.length) {
                    continue;
                }
                Object val = arr[slot];
                if (val != null) {
                    arr[slot] = null;
                    nonNullCount.decrementAndGet();
                    prunedKeys[prunedCount] = key;
                    prunedValues[prunedCount] = val;
                    prunedCount++;
                }
            }
            retired = nonNullCount.get() == 0 && state.compareAndSet(STATE_INACTIVE, STATE_UNLOADED);
        }
        for (int i = 0; i < prunedCount; i++) {
            prunedKeys[i].fireUnload(prunedValues[i], errorHandler);
        }
        return retired;
    }

    boolean tryRetireIfEmptyInactive() {
        if (!isEmpty() || state.get() != STATE_INACTIVE) {
            return false;
        }
        synchronized (this) {
            return nonNullCount.get() == 0 && state.compareAndSet(STATE_INACTIVE, STATE_UNLOADED);
        }
    }

    void forceUnload(ChunkKey<?>[] keys) {
        int prev = state.getAndSet(STATE_UNLOADED);
        if (prev == STATE_UNLOADED) {
            return;
        }
        @Nullable Object[] drained;
        synchronized (this) {
            drained = this.slots;
            this.slots = new Object[drained.length];
            nonNullCount.set(0);
        }
        if (prev == STATE_ACTIVE) {
            fireDeactivateSnapshot(keys, drained);
        }
        fireUnloadSnapshot(keys, drained);
    }

    void detachSlot(ChunkKey<?> key) {
        Object removed;
        synchronized (this) {
            int slot = key.slot();
            @Nullable Object[] arr = this.slots;
            if (slot >= arr.length) {
                return;
            }
            removed = arr[slot];
            if (removed != null) {
                arr[slot] = null;
                nonNullCount.decrementAndGet();
            }
        }
        if (removed != null) {
            key.fireUnload(removed, errorHandler);
        }
    }

    private void fireDeactivateAll(ChunkKey<?>[] keys) {
        fireDeactivateSnapshot(keys, this.slots);
    }

    private void fireDeactivateSnapshot(ChunkKey<?>[] keys, @Nullable Object[] snapshot) {
        for (int i = 0; i < keys.length; i++) {
            ChunkKey<?> key = keys[i];
            int slot = key.slot();
            Object val = slot < snapshot.length ? snapshot[slot] : null;
            if (val != null) {
                key.fireDeactivate(val, errorHandler);
            }
        }
    }

    private void fireUnloadSnapshot(ChunkKey<?>[] keys, @Nullable Object[] snapshot) {
        for (int i = 0; i < keys.length; i++) {
            ChunkKey<?> key = keys[i];
            int slot = key.slot();
            Object val = slot < snapshot.length ? snapshot[slot] : null;
            if (val != null) {
                key.fireUnload(val, errorHandler);
            }
        }
    }

    private void ensureNotUnloaded() {
        if (state.get() == STATE_UNLOADED) {
            throw new IllegalStateException("AetherChunk is unloaded: " + world.id() + "@" + chunkX() + "," + chunkZ());
        }
    }

    private @Nullable Object[] ensureCapacityLocked(int slot) {
        @Nullable Object[] arr = this.slots;
        if (slot < arr.length) {
            return arr;
        }
        int nextSize = Math.max(slot + 1, arr.length * 2);
        @Nullable Object[] grown = Arrays.copyOf(arr, nextSize);
        this.slots = grown;
        return grown;
    }
}
