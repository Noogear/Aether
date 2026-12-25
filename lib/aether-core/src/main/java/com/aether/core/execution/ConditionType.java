package com.aether.core.execution;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.registry.AssetKey;
import com.aether.core.registry.RegistryKey;

import java.util.Objects;

/**
 * Extensible condition predicate registered into {@link #REGISTRY_KEY}. Compatibility modules
 * may register safe fallbacks such as {@link #alwaysFalse(AssetKey)} when soft dependencies
 * are absent.
 */
@ThreadSafe
public interface ConditionType {

    RegistryKey<ConditionType> REGISTRY_KEY = RegistryKey.of("aether:condition_type", ConditionType.class);

    AssetKey id();

    default int estimatedCost() {
        return 10;
    }

    default boolean isPure() {
        return true;
    }

    boolean test(ExecutionContext ctx, CompiledArgs args);

    static ConditionType alwaysFalse(AssetKey id) {
        Objects.requireNonNull(id, "id");
        return new ConditionType() {
            @Override public AssetKey id() { return id; }
            @Override public int estimatedCost() { return 0; }
            @Override public boolean test(ExecutionContext ctx, CompiledArgs args) { return false; }
        };
    }
}
