package com.aether.sky.api;

import com.aether.core.kernel.ResourceScope.Registration;
import java.util.UUID;

/** Aggregates signed minor-unit or capacity changes separately from floating-point multipliers. */
public interface IslandModifierService {
    interface Provider {
        long bonus(UUID island, String key);
        double factor(UUID island, String key);
    }

    Registration register(String key, Provider provider);
    long total(UUID island, String key, long base);
    double multiplier(UUID island, String key);
}
