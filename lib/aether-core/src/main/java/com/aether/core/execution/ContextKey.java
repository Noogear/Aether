package com.aether.core.execution;

import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Immutable typed key indexing directly into an {@link ExecutionContext} slot array.
 *
 * @param <T> slot value type
 */
public final class ContextKey<T> {

    public final int slot;
    public final AssetKey id;
    public final @Nullable ChainResolver<T> chainResolver;

    ContextKey(int slot, AssetKey id, @Nullable ChainResolver<T> chainResolver) {
        this.slot = slot;
        this.id = Objects.requireNonNull(id, "id");
        this.chainResolver = chainResolver;
    }

    @Override
    public String toString() {
        return "ContextKey[" + id + ", slot=" + slot + "]";
    }
}
