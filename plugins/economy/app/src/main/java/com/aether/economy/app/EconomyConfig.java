package com.aether.economy.app;

import net.kyori.adventure.text.Component;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.db.DatabaseConfig;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import org.jspecify.annotations.Nullable;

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

    private record RawCurrency(
            String displayName, String symbol, int scale,
            long defaultBalanceMinor, long maxBalanceMinor,
            boolean vaultPrimary, boolean payable, int payTaxPpm, boolean islandBankAllowed
    ) {}

    private record RawConfig(DatabaseConfig database, long threshold, Map<String, RawCurrency> rawCurrencies) {}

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
            RawCurrency::new
    );

    static void validateReload(EconomyConfig previous, EconomyConfig next) {
        if (!previous.database.equals(next.database)) throw new IllegalArgumentException("Database changes require restart");
        for (var existing : previous.currencies.all()) {
            var replacement = next.currencies.find(existing.id());
            if (replacement == null || replacement.scale() != existing.scale()
                    || replacement.rules().islandBankAllowed() != existing.rules().islandBankAllowed()) {
                throw new IllegalArgumentException("Currency removal, scale and island banking changes require restart: " + existing.id());
            }
        }
    }

    public EconomyConfig {
        Objects.requireNonNull(database, "database");
        Objects.requireNonNull(currencies, "currencies");
    }

    /** Returns the declarative {@link YamlCodec} decoding {@code AetherEconomy}'s {@code config.yml}. */
    public static YamlCodec<EconomyConfig> codec(Path dataDir) {
        Objects.requireNonNull(dataDir, "dataDir");
        DatabaseConfig defaultDb = DatabaseConfig.sqlite(dataDir.resolve(DEFAULT_DB_FILE), DEFAULT_POOL_NAME);
        YamlCodec<RawConfig> rawCodec = YamlCodec.record(
                DatabaseConfig.codec(dataDir, DEFAULT_DB_FILE, DEFAULT_POOL_NAME).optional("database", defaultDb),
                YamlCodec.longRange(0L, Long.MAX_VALUE).optional("pay-confirm-threshold-minor", 1_000_000L),
                YamlCodec.mapOf(CURRENCY_CODEC).optional("currencies", Map.of()),
                RawConfig::new
        );
        return (node, diagnostics) -> {
            RawConfig raw = rawCodec.decode(node, diagnostics);
            return raw == null ? null : assemble(raw, node, diagnostics);
        };
    }

    private static @Nullable EconomyConfig assemble(RawConfig raw, YamlNode rootNode, ConfigDiagnostics diag) {
        if (raw.database().dialect() != com.aether.core.db.SqlDialect.SQLITE) {
            diag.error(rootNode.span(), "database", "The economy ledger requires SQLite");
            return null;
        }
        List<CurrencySpec> specs = new ArrayList<>(Math.max(1, raw.rawCurrencies().size()));
        int primaryCount = 0;
        boolean failed = false;
        for (var entry : raw.rawCurrencies().entrySet()) {
            CurrencySpec spec = buildCurrency(entry.getKey(), entry.getValue(), rootNode, diag);
            if (spec == null) {
                failed = true;
                continue;
            }
            if (spec.rules().vaultPrimary() && ++primaryCount > 1) {
                diag.error(rootNode.span(), "currencies." + entry.getKey() + ".vault-primary",
                        "Multiple vault-primary currencies configured");
                failed = true;
                continue;
            }
            specs.add(spec);
        }
        if (failed) return null;
        if (specs.isEmpty()) {
            diag.error(rootNode.span(), "currencies", "At least one currency must be configured");
            return null;
        }
        if (primaryCount == 0) {
            diag.error(rootNode.span(), "currencies", "Exactly one currency must set vault-primary: true");
            return null;
        }
        try {
            return new EconomyConfig(raw.database(), raw.threshold(), new CurrencyRegistry(specs));
        } catch (IllegalArgumentException ex) {
            diag.error(rootNode.span(), "currencies", ex.getMessage());
            return null;
        }
    }

    private static @Nullable CurrencySpec buildCurrency(
            String key, RawCurrency c, YamlNode rootNode, ConfigDiagnostics diag
    ) {
        String basePath = "currencies." + key;
        CurrencyId id;
        try {
            id = CurrencyId.of(key);
        } catch (IllegalArgumentException ex) {
            diag.error(rootNode.span(), basePath, ex.getMessage());
            return null;
        }
        if (c.defaultBalanceMinor() > c.maxBalanceMinor()) {
            diag.error(rootNode.span(), basePath + ".default-balance-minor",
                    "default-balance-minor (" + c.defaultBalanceMinor() + ") exceeds max-balance-minor (" + c.maxBalanceMinor() + ")");
            return null;
        }
        Component name = c.displayName().isBlank()
                ? Component.translatable("aether.economy.currencies." + id.code()).fallback(id.code())
                : Component.text(c.displayName());
        CurrencySpec.Rules rules = new CurrencySpec.Rules(
                c.defaultBalanceMinor(), c.maxBalanceMinor(),
                c.vaultPrimary(), c.payable(), c.payTaxPpm(), c.islandBankAllowed()
        );
        return new CurrencySpec(id, name, c.symbol(), c.scale(), rules);
    }
}
