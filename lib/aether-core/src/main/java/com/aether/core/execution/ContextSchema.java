package com.aether.core.execution;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable schema allocating compact integer slot indices for {@link ContextKey} instances
 * and mapping dotted placeholder namespaces to their backing keys.
 */
@ThreadSafe
public final class ContextSchema {

    public static final ContextSchema EMPTY = new ContextSchema(0, Map.of());

    private final int slotCount;
    private final Map<String, ContextKey<?>> byNamespace;

    private ContextSchema(int slotCount, Map<String, ContextKey<?>> byNamespace) {
        this.slotCount = slotCount;
        this.byNamespace = Map.copyOf(byNamespace);
    }

    public static Builder builder() {
        return new Builder();
    }

    public int slotCount() {
        return slotCount;
    }

    public @Nullable ContextKey<?> byNamespace(String namespace) {
        return byNamespace.get(namespace);
    }

    public boolean hasNamespace(String namespace) {
        return byNamespace.containsKey(namespace);
    }

    /** Non-thread-safe builder producing an immutable {@link ContextSchema}. */
    public static final class Builder {
        private int nextSlot;
        private final Map<String, ContextKey<?>> byNamespace = new LinkedHashMap<>();

        private Builder() {}

        public <T> ContextKey<T> register(String id) {
            return new ContextKey<>(nextSlot++, AssetKey.parse(id), null);
        }

        public <T> ContextKey<T> register(String namespace, String id, @Nullable ChainResolver<T> resolver) {
            Objects.requireNonNull(namespace, "namespace");
            if (namespace.isBlank()) {
                throw new IllegalArgumentException("Context namespace cannot be blank");
            }
            if (byNamespace.containsKey(namespace)) {
                throw new IllegalStateException("Context namespace already registered: " + namespace);
            }
            ContextKey<T> key = new ContextKey<>(nextSlot++, AssetKey.parse(id), resolver);
            byNamespace.put(namespace, key);
            return key;
        }

        public ContextSchema build() {
            return nextSlot == 0 ? EMPTY : new ContextSchema(nextSlot, byNamespace);
        }
    }
}
