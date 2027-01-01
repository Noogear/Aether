package com.aether.gameplay.economy;

import com.aether.core.math.MoneyMath128;
import net.kyori.adventure.text.Component;
import java.util.Objects;

/** Immutable currency specification defining display, scale, caps, tax, and Vault mapping. */
public record CurrencySpec(
        CurrencyId id,
        Component displayName,
        String symbol,
        int scale,
        Rules rules
) {
    /** Balance caps, P2P transfer tax, Vault binding, and island-bank rules for a currency. */
    public record Rules(
            long defaultBalanceMinor,
            long maxBalanceMinor,
            boolean vaultPrimary,
            boolean payable,
            int payTaxPpm,
            boolean islandBankAllowed
    ) {
        public Rules {
            if (defaultBalanceMinor < 0L || maxBalanceMinor <= 0L || defaultBalanceMinor > maxBalanceMinor) {
                throw new IllegalArgumentException(
                        "Invalid balance bounds: default=" + defaultBalanceMinor + ", max=" + maxBalanceMinor
                );
            }
            if (payTaxPpm < 0 || payTaxPpm > MoneyMath128.PPM_ONE) {
                throw new IllegalArgumentException("payTaxPpm must be 0..1_000_000: " + payTaxPpm);
            }
        }
    }

    public CurrencySpec {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(symbol, "symbol");
        Objects.requireNonNull(rules, "rules");
        if (scale < 0 || scale > 6) {
            throw new IllegalArgumentException("Currency scale must be 0..6: " + scale);
        }
    }

    public String format(long minor) {
        return symbol + MoneyMath128.formatMinor(minor, scale);
    }

    public double toMajorDouble(long minor) {
        return (double) minor / (double) MoneyMath128.pow10(scale);
    }
}
