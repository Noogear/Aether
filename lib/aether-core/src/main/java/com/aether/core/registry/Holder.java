package com.aether.core.registry;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Stable indirection to a registered entry, supporting either an inline {@link Direct} value
 * or an in-place rebindable {@link Reference} managed by {@link AetherRegistry}.
 *
 * @param <T> held value type
 */
public sealed interface Holder<T> permits Holder.Direct, Holder.Reference {

    AssetKey key();

    T value();

    boolean isBound();

    /** Compact registry index, or {@code -1} when unbound or direct. */
    int rawId();

    static <T> Direct<T> direct(AssetKey key, T value) {
        return new Direct<>(key, value);
    }

    /** Immutable inline holder that is always bound and carries no registry index. */
    record Direct<T>(AssetKey key, T value) implements Holder<T> {
        public Direct {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(value, "value");
        }

        @Override
        public boolean isBound() {
            return true;
        }

        @Override
        public int rawId() {
            return -1;
        }
    }

    /** Live reference whose target value and compact raw ID are rebound in place on reload. */
    final class Reference<T> implements Holder<T> {
        private final AssetKey key;
        private volatile @Nullable T value;
        private volatile int rawId = -1;

        Reference(AssetKey key) {
            this.key = Objects.requireNonNull(key, "key");
        }

        @Override
        public AssetKey key() {
            return key;
        }

        @Override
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

        @Override
        public boolean isBound() {
            return value != null;
        }

        @Override
        public int rawId() {
            return rawId;
        }

        void rebind(T nextValue, int nextRawId) {
            this.value = Objects.requireNonNull(nextValue, "nextValue");
            this.rawId = nextRawId;
        }

        void unbind() {
            this.value = null;
            this.rawId = -1;
        }

        @Override
        public String toString() {
            return "Holder.Reference[" + key + (isBound() ? ", rawId=" + rawId : ", unbound") + "]";
        }
    }
}
