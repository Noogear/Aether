package com.aether.engine.world.chunk;

import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Typed slot descriptor for per-chunk attachment data stored in {@link AetherChunk}.
 * Slots are allocated by a {@link ChunkKeyRegistry} with lifecycle callbacks fired outside locks.
 *
 * @param <T> attached value type
 */
public final class ChunkKey<T> {

    private final int slot;
    private final AssetKey id;
    private final @Nullable Supplier<T> factory;
    private final @Nullable Consumer<T> onActivate;
    private final @Nullable Consumer<T> onDeactivate;
    private final @Nullable Consumer<T> onUnload;
    private final boolean persistAcrossUnload;

    ChunkKey(
            int slot,
            AssetKey id,
            @Nullable Supplier<T> factory,
            @Nullable Consumer<T> onActivate,
            @Nullable Consumer<T> onDeactivate,
            @Nullable Consumer<T> onUnload,
            boolean persistAcrossUnload
    ) {
        this.slot = slot;
        this.id = Objects.requireNonNull(id, "id");
        this.factory = factory;
        this.onActivate = onActivate;
        this.onDeactivate = onDeactivate;
        this.onUnload = onUnload;
        this.persistAcrossUnload = persistAcrossUnload;
    }

    public int slot() {
        return slot;
    }

    public AssetKey id() {
        return id;
    }

    public boolean persistAcrossUnload() {
        return persistAcrossUnload;
    }

    @Nullable Supplier<T> defaultFactory() {
        return factory;
    }

    @SuppressWarnings("unchecked")
    void fireActivate(Object value, Consumer<Throwable> errorHandler) {
        invokeCallback(onActivate, (T) value, errorHandler);
    }

    @SuppressWarnings("unchecked")
    void fireDeactivate(Object value, Consumer<Throwable> errorHandler) {
        invokeCallback(onDeactivate, (T) value, errorHandler);
    }

    @SuppressWarnings("unchecked")
    void fireUnload(Object value, Consumer<Throwable> errorHandler) {
        invokeCallback(onUnload, (T) value, errorHandler);
    }

    private static <T> void invokeCallback(@Nullable Consumer<T> callback, T value, Consumer<Throwable> errorHandler) {
        if (callback == null) {
            return;
        }
        try {
            callback.accept(value);
        } catch (Throwable failure) {
            errorHandler.accept(failure);
            if (failure instanceof Error err) {
                throw err;
            }
        }
    }

    @Override
    public String toString() {
        return "ChunkKey[" + id + ", slot=" + slot + ", persist=" + persistAcrossUnload + "]";
    }
}
