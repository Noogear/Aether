package com.aether.core.execution;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable schema allocating compact integer slot indices for {@link ContextKey} instances
 * and mapping dotted placeholder namespaces (including shared-slot aliases) to bindings.
 */
@ThreadSafe
public final class ContextSchema {

    public static final ContextSchema EMPTY = new ContextSchema(0, Map.of());

    /** Pre-bound slot index and chain resolver for a dotted parameter namespace. */
    record NamespaceBinding(int slot, ChainResolver<?> resolver) {}

    private final int slotCount;
    private final Map<String, NamespaceBinding> byNamespace;

    private ContextSchema(int slotCount, Map<String, NamespaceBinding> byNamespace) {
        this.slotCount = slotCount;
        this.byNamespace = Map.copyOf(byNamespace);
    }

    public static Builder builder() {
        return new Builder();
    }

    public int slotCount() {
        return slotCount;
    }

    @Nullable NamespaceBinding binding(String namespace) {
        return byNamespace.get(namespace);
    }

    public boolean hasNamespace(String namespace) {
        return byNamespace.containsKey(namespace);
    }

    /** Non-thread-safe builder producing an immutable {@link ContextSchema}. */
    public static final class Builder {
        private int nextSlot;
        private final Map<String, NamespaceBinding> byNamespace = new LinkedHashMap<>();

        private Builder() {}

        public <T> ContextKey<T> register(String id) {
            return new ContextKey<>(nextSlot++, AssetKey.parse(id), null);
        }

        public <T> ContextKey<T> register(String namespace, String id, ChainResolver<T> resolver) {
            validateNamespace(namespace);
            Objects.requireNonNull(resolver, "resolver");
            ContextKey<T> key = new ContextKey<>(nextSlot++, AssetKey.parse(id), resolver);
            byNamespace.put(namespace, new NamespaceBinding(key.slot, resolver));
            return key;
        }

        /** Binds an additional namespace directly onto an existing slot without allocating another array slot. */
        public <T> Builder alias(String namespace, ContextKey<T> existingKey, ChainResolver<T> resolver) {
            validateNamespace(namespace);
            Objects.requireNonNull(existingKey, "existingKey");
            Objects.requireNonNull(resolver, "resolver");
            if (existingKey.slot >= nextSlot) {
                throw new IllegalArgumentException("ContextKey does not belong to this schema builder: " + existingKey.id);
            }
            byNamespace.put(namespace, new NamespaceBinding(existingKey.slot, resolver));
            return this;
        }

        public ContextSchema build() {
            return nextSlot == 0 ? EMPTY : new ContextSchema(nextSlot, byNamespace);
        }

        private void validateNamespace(String namespace) {
            Objects.requireNonNull(namespace, "namespace");
            if (namespace.isBlank()) throw new IllegalArgumentException("Context namespace cannot be blank");
            if (byNamespace.containsKey(namespace)) {
                throw new IllegalStateException("Context namespace already registered: " + namespace);
            }
        }
    }
}
