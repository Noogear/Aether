package com.aether.core.registry;

import org.jspecify.annotations.Nullable;

/**
 * Stable indirection to a registered entry whose target value is rebound in place on reload.
 *
 * @param <T> held value type
 */
public final class Holder<T> {

    private final AssetKey key;
    private volatile @Nullable T value;

    Holder(AssetKey key) {
        this.key = key;
    }

    public AssetKey key() {
        return key;
    }

    public T value() {
        T current = value;
        if (current == null) {
            throw new IllegalStateException("Holder is not bound: " + key);
        }
        return current;
    }

    public @Nullable T valueOrNull() {
        return value;
    }

    public boolean isBound() {
        return value != null;
    }

    void rebind(T nextValue) {
        this.value = nextValue;
    }

    void unbind() {
        this.value = null;
    }

    @Override
    public String toString() {
        return "Holder[" + key + (value != null ? ", bound" : ", unbound") + "]";
    }
}
