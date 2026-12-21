package com.aether.engine.item;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.TypeRegistry;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntFunction;

/**
 * Package-private prefix-routing adapter over {@link TypeRegistry} shared by {@link ItemRegistry}
 * and {@link BlockRegistry} to eliminate duplicated namespace splitting, alias normalization,
 * zero-allocation provider array snapshotting, and external reload epoch tracking.
 */
@ThreadSafe
final class NamespacedRouter<P> {

    private final TypeRegistry<P> providers = new TypeRegistry<>();
    private final AtomicLong externalEpoch = new AtomicLong();
    private final IntFunction<P[]> arrayFactory;

    NamespacedRouter(IntFunction<P[]> arrayFactory) {
        this.arrayFactory = Objects.requireNonNull(arrayFactory, "arrayFactory");
    }

    Registration register(String namespace, List<String> aliases, P provider, String owner, int priority) {
        return providers.register(namespace, provider, owner, priority, aliases);
    }

    int unregisterOwner(String owner) {
        return providers.unregisterOwner(owner);
    }

    long epoch() {
        return providers.epoch() + externalEpoch.get();
    }

    long bumpEpoch() {
        return providers.epoch() + externalEpoch.incrementAndGet();
    }

    P[] activeProviders() {
        return providers.valuesArray(arrayFactory);
    }

    /** Returns the index of the first {@code ':'} separator, or {@code -1} if invalid. */
    static int separator(String namespacedId) {
        if (namespacedId.isBlank()) return -1;
        int sep = namespacedId.indexOf(':');
        return (sep > 0 && sep < namespacedId.length() - 1) ? sep : -1;
    }

    @Nullable P findProvider(String namespacedId, int sep) {
        return providers.find(namespacedId.substring(0, sep));
    }

    @Nullable P findProvider(String namespacedId) {
        int sep = separator(namespacedId);
        return sep < 0 ? null : providers.find(namespacedId.substring(0, sep));
    }

    boolean hasPrefix(@Nullable String namespacedId) {
        if (namespacedId == null) return false;
        int sep = separator(namespacedId);
        return sep >= 0 && providers.contains(namespacedId.substring(0, sep));
    }

    String normalizeId(String rawId) {
        String trimmed = Objects.requireNonNull(rawId, "rawId").strip();
        int sep = separator(trimmed);
        if (sep < 0) return trimmed.toLowerCase(Locale.ROOT);
        String prefix = trimmed.substring(0, sep).strip();
        String canonical = providers.primaryKeyOf(prefix);
        String local = trimmed.substring(sep + 1).strip().toLowerCase(Locale.ROOT);
        return (canonical != null ? canonical : prefix.toLowerCase(Locale.ROOT)) + ":" + local;
    }

    void clear() {
        providers.clear();
    }
}
