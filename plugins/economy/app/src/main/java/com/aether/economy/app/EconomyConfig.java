package com.aether.economy.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlSection;
import com.aether.core.db.DatabaseConfig;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable declarative configuration snapshot for {@code AetherEconomy}, decoded via {@link YamlCodec}. */
public record EconomyConfig(
        DatabaseConfig database,
        long payConfirmThresholdMinor,
        CurrencyRegistry currencies
) {
    private static final String DEFAULT_DB_FILE = "economy.db";
    private static final String DEFAULT_POOL_NAME = "aether-economy";
    private static final long DEFAULT_MAX_BALANCE = 90_000_000_000_000L;

    private record RawCurrency(String displayName, String symbol, int scale, CurrencySpec.Rules rules) {}

    private static final YamlCodec<RawCurrency> CURRENCY_CODEC = YamlCodec.record(
            YamlCodec.STRING.optional("display-name", ""),
            YamlCodec.STRING.optional("symbol", ""),
            YamlCodec.intRange(0, 6).optional("scale", 2),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("default-balance-minor", 0L),
            YamlCodec.longRange(1L, Long.MAX_VALUE).optional("max-balance-minor", DEFAULT_MAX_BALANCE),
            YamlCodec.BOOL.optional("vault-primary", false),
            YamlCodec.BOOL.optional("payable", true),
            YamlCodec.intRange(0, 1_000_000).optional("pay-tax-ppm", 0),
            YamlCodec.BOOL.optional("island-bank-allowed", true),
            (dn, sym, scale, defBal, maxBal, vp, pay, tax, bank) -> new RawCurrency(
                    dn, sym, scale, new CurrencySpec.Rules(defBal, maxBal, vp, pay, tax, bank)
            )
    );

    public EconomyConfig {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(currencies, "currencies");
    }

    /** Returns the declarative {@link YamlCodec} decoding {@code AetherEconomy}'s {@code config.yml}. */
    public static YamlCodec<EconomyConfig> codec(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir");
        DatabaseConfig defaultDb = DatabaseConfig.sqlite(dataDir.resolve(DEFAULT_DB_FILE), DEFAULT_POOL_NAME);
        return YamlCodec.record(
                DatabaseConfig.codec(dataDir, DEFAULT_DB_FILE, DEFAULT_POOL_NAME).optional("database", defaultDb),
                YamlCodec.longRange(0L, Long.MAX_VALUE).optional("pay-confirm-threshold-minor", 1_000_000L),
                YamlCodec.mapOf(CURRENCY_CODEC).optional("currencies", Map.of()),
                EconomyConfig::assemble
        );
    }

    /** Convenience parser decoding {@code root} via {@link #codec(Path)}, throwing on validation errors. */
    public static EconomyConfig parse(YamlSection root, Path dataDir) {
        Objects.requireNonNull(root, "root");
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        EconomyConfig parsed = codec(dataDir).decode(root, diagnostics);
        diagnostics.throwIfErrors(root.sourceName());
        return Objects.requireNonNull(parsed);
    }

    private static EconomyConfig assemble(
            DatabaseConfig db, long threshold, Map<String, RawCurrency> rawCurrencies
    ) {
        List<CurrencySpec> specs = new ArrayList<>(Math.max(1, rawCurrencies.size()));
        for (var entry : rawCurrencies.entrySet()) {
            String key = entry.getKey();
            RawCurrency c = entry.getValue();
            String name = c.displayName().isBlank() ? key : c.displayName();
            specs.add(new CurrencySpec(CurrencyId.of(key), name, c.symbol(), c.scale(), c.rules()));
        }
        if (specs.isEmpty()) {
            specs.add(new CurrencySpec(
                    CurrencyId.COINS, "Coins", "⛁", 2,
                    new CurrencySpec.Rules(10_000L, DEFAULT_MAX_BALANCE, true, true, 10_000, true)
            ));
        }
        return new EconomyConfig(db, threshold, new CurrencyRegistry(specs));
    }
}
