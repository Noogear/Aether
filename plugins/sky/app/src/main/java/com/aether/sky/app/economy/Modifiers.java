package com.aether.sky.app.economy;

import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.registry.TypeRegistry;
import com.aether.sky.api.IslandModifierService;

import java.util.UUID;

/** Combines island capacity bonuses and machine multipliers. */
public final class Modifiers implements IslandModifierService {
    private final TypeRegistry<Provider> providers = new TypeRegistry<>();

    @Override public Registration register(String key, Provider provider) { return providers.register(key, provider); }

    @Override
    public long total(UUID id, String key, long base) {
        long result = base;
        for (Provider provider : providers.values()) result = Math.addExact(result, provider.bonus(id, key));
        return result;
    }

    @Override
    public double multiplier(UUID id, String key) {
        double result = 1;
        for (Provider provider : providers.values()) result *= provider.factor(id, key);
        if (!Double.isFinite(result) || result < 0) throw new IllegalStateException("Invalid island modifier " + key);
        return result;
    }
}
