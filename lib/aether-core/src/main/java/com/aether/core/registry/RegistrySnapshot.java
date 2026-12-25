package com.aether.core.registry;

import java.util.List;
import java.util.Objects;

/**
 * Immutable inspection summary of a single {@link AetherRegistry} inside a {@link RegistryHub}.
 */
public record RegistrySnapshot(
        AssetKey id,
        int size,
        int holderCount,
        long epoch,
        List<String> sampleKeys
) {
    public RegistrySnapshot {
        Objects.requireNonNull(id, "id");
        if (size < 0) {
            throw new IllegalArgumentException("size cannot be negative");
        }
        if (holderCount < 0) {
            throw new IllegalArgumentException("holderCount cannot be negative");
        }
        if (epoch < 0L) {
            throw new IllegalArgumentException("epoch cannot be negative");
        }
        sampleKeys = List.copyOf(Objects.requireNonNull(sampleKeys, "sampleKeys"));
    }
}
