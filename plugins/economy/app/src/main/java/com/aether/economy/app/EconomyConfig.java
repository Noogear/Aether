package com.aether.economy.app;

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

/** Immutable declarative configuration snapshot for {@code AetherEconomy}. */
public record EconomyConfig(
        YamlSection databaseSection,
        long payConfirmThresholdMinor,
        CurrencyRegistry currencies
) {
    public EconomyConfig {
        Objects.requireNonNull(databaseSection, "databaseSection");
        Objects.requireNonNull(currencies, "currencies");
    }

    public DatabaseConfig databaseConfig(Path dataDir) {
        return DatabaseConfig.fromYaml(databaseSection, dataDir, "economy.db", "aether-economy");
    }

    public static EconomyConfig fromYaml(YamlSection root) {
        YamlSection dbSec = root.section("database");
        long threshold = root.longValue("pay-confirm-threshold-minor", 1_000_000L);
        Map<String, YamlSection> currencySections = root.sections("currencies");
        List<CurrencySpec> specs = new ArrayList<>();
        for (var entry : currencySections.entrySet()) {
            specs.add(parseCurrency(entry.getKey(), entry.getValue()));
        }
        if (specs.isEmpty()) {
            specs.add(new CurrencySpec(
                    CurrencyId.COINS, "金币", "⛁", 2,
                    new CurrencySpec.Rules(10_000L, 90_000_000_000_000L, true, true, 10_000, true)
            ));
        }
        return new EconomyConfig(dbSec, threshold, new CurrencyRegistry(specs));
    }

    private static CurrencySpec parseCurrency(String key, YamlSection sec) {
        CurrencySpec.Rules rules = new CurrencySpec.Rules(
                sec.longValue("default-balance-minor", 0L),
                sec.longValue("max-balance-minor", 90_000_000_000_000L),
                sec.boolValue("vault-primary", false),
                sec.boolValue("payable", true),
                sec.intValue("pay-tax-ppm", 0),
                sec.boolValue("island-bank-allowed", true)
        );
        return new CurrencySpec(
                CurrencyId.of(key),
                sec.string("display-name", key),
                sec.string("symbol", ""),
                sec.intValue("scale", 2),
                rules
        );
    }
}
