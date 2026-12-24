package com.aether.sky.api;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;

import java.util.UUID;

/** Aggregates signed minor-unit or capacity changes separately from floating-point multipliers. */
@ThreadSafe
public interface IslandModifierService {
    /** Contributes additive integer bonuses and multiplicative factors for modifier keys. */
    interface Provider {
        default long bonus(UUID island, String key) { return 0L; }
        default double factor(UUID island, String key) { return 1.0; }
    }

    Registration register(String providerId, Provider provider);
    long total(UUID island, String key, long base);
    double multiplier(UUID island, String key);
}
