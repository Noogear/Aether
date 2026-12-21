package com.aether.gameplay.economy;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.key.Keyed;

import java.util.Locale;
import java.util.Objects;

/**
 * Immutable lowercase currency identifier implementing Adventure {@link Keyed} ({@code aether:<code>})
 * for seamless interop with Paper registries, DataComponents, and CraftEngine keys.
 */
public record CurrencyId(String code) implements Keyed {

    public static final String NAMESPACE = "aether";
    public static final CurrencyId COINS = of("coins");

    public CurrencyId {
        Objects.requireNonNull(code, "code");
        String normalized = code.strip().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || normalized.length() > 32 || !Key.parseableValue(normalized)) {
            throw new IllegalArgumentException("Invalid currency code: " + code);
        }
        code = normalized;
    }

    public static CurrencyId of(String code) {
        return new CurrencyId(code);
    }

    public static CurrencyId of(Key namespacedKey) {
        Objects.requireNonNull(namespacedKey, "namespacedKey");
        return new CurrencyId(namespacedKey.value());
    }

    @Override
    public Key key() {
        return Key.key(NAMESPACE, code);
    }
}
