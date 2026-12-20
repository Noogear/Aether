package com.aether.gameplay.economy;

import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Immutable O(1) lookup registry for all configured currencies and the Vault primary currency. */
public final class CurrencyRegistry {

    private final Map<String, CurrencySpec> byKey;
    private final @Nullable CurrencySpec vaultPrimary;

    public CurrencyRegistry(Collection<CurrencySpec> specs) {
        Objects.requireNonNull(specs, "specs");
        Map<String, CurrencySpec> map = new LinkedHashMap<>(specs.size());
        CurrencySpec primary = null;
        for (CurrencySpec spec : specs) {
            Objects.requireNonNull(spec, "spec");
            if (map.putIfAbsent(spec.id().code(), spec) != null) {
                throw new IllegalArgumentException("Duplicate currency key: " + spec.id().code());
            }
            if (spec.vaultPrimary()) {
                if (primary != null) {
                    throw new IllegalArgumentException("Multiple vault-primary currencies configured");
                }
                primary = spec;
            }
        }
        this.byKey = Collections.unmodifiableMap(map);
        this.vaultPrimary = primary != null ? primary : (map.isEmpty() ? null : map.values().iterator().next());
    }

    public Collection<CurrencySpec> all() {
        return byKey.values();
    }

    public Optional<CurrencySpec> find(String key) {
        if (key.isBlank()) return Optional.empty();
        return Optional.ofNullable(byKey.get(key.strip().toLowerCase(Locale.ROOT)));
    }

    public Optional<CurrencySpec> find(CurrencyId id) {
        return Optional.ofNullable(byKey.get(id.code()));
    }

    public CurrencySpec require(CurrencyId id) {
        CurrencySpec spec = byKey.get(id.code());
        if (spec == null) {
            throw new IllegalArgumentException("Unknown currency: " + id.code());
        }
        return spec;
    }

    public CurrencySpec require(String key) {
        return find(key).orElseThrow(() -> new IllegalArgumentException("Unknown currency: " + key));
    }

    public CurrencySpec primaryVault() {
        if (vaultPrimary == null) {
            throw new IllegalStateException("No currencies registered");
        }
        return vaultPrimary;
    }
}
