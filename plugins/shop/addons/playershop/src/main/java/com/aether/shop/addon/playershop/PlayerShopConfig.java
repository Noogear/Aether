package com.aether.shop.addon.playershop;

import com.aether.core.config.YamlCodec;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.permission.NumericLimitPolicy;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;

import static com.aether.core.config.YamlCodec.intRange;

/** 物理箱子店可重载配置：税率、玩家与区域数量配额、悬浮价签预算与单笔上限。 */
final class PlayerShopConfig {
    static final String QUOTA_KEY = "shop_boxes";
    static final String BYPASS_QUOTA = "aethershop.boxes.unlimited";

    static final YamlCodec<PlayerShopConfig> CODEC = YamlCodec.record(
            intRange(0, 500_000).required("tax-ppm"),
            intRange(0, 10_000).required("default-player-limit"),
            intRange(0, 10_000).required("default-region-limit"),
            intRange(1, 256).required("hologram-budget"),
            intRange(4, 64).required("hologram-radius"),
            intRange(1, 36).required("max-trade-stacks"),
            intRange(5, 300).required("quote-ttl-seconds"),
            PlayerShopConfig::new).strictRecords();

    private final int taxPpm;
    private final int defaultPlayerLimit;
    private final int defaultRegionLimit;
    private final int hologramBudget;
    private final int hologramRadius;
    private final int maxTradeStacks;
    private final int quoteTtlSeconds;
    private final NumericLimitPolicy playerLimitPolicy;

    PlayerShopConfig(int taxPpm, int defaultPlayerLimit, int defaultRegionLimit,
                     int hologramBudget, int hologramRadius, int maxTradeStacks, int quoteTtlSeconds) {
        this.taxPpm = taxPpm;
        this.defaultPlayerLimit = defaultPlayerLimit;
        this.defaultRegionLimit = defaultRegionLimit;
        this.hologramBudget = hologramBudget;
        this.hologramRadius = hologramRadius;
        this.maxTradeStacks = maxTradeStacks;
        this.quoteTtlSeconds = quoteTtlSeconds;
        this.playerLimitPolicy = new NumericLimitPolicy(
                "aethershop_boxes", "aethershop.boxes.", BYPASS_QUOTA, Map.of(), defaultPlayerLimit);
    }

    int taxPpm() { return taxPpm; }
    int defaultPlayerLimit() { return defaultPlayerLimit; }
    int defaultRegionLimit() { return defaultRegionLimit; }
    int hologramBudget() { return hologramBudget; }
    int hologramRadius() { return hologramRadius; }
    int maxTradeStacks() { return maxTradeStacks; }
    int quoteTtlSeconds() { return quoteTtlSeconds; }
    NumericLimitPolicy playerLimitPolicy() { return playerLimitPolicy; }

    int maxTradeQuantity(ItemStack item) {
        return Math.multiplyExact(Math.max(1, item.getMaxStackSize()), maxTradeStacks);
    }

    static long tax(long gross, int taxPpm) {
        return taxPpm == 0 ? 0L : MoneyMath128.multiplyPpm(gross, taxPpm, MoneyMath128.Rounding.FLOOR);
    }

    long tax(long gross) { return tax(gross, taxPpm); }

    @Override public boolean equals(@Nullable Object other) {
        return other instanceof PlayerShopConfig that
                && taxPpm == that.taxPpm
                && defaultPlayerLimit == that.defaultPlayerLimit
                && defaultRegionLimit == that.defaultRegionLimit
                && hologramBudget == that.hologramBudget
                && hologramRadius == that.hologramRadius
                && maxTradeStacks == that.maxTradeStacks
                && quoteTtlSeconds == that.quoteTtlSeconds;
    }

    @Override public int hashCode() {
        return Objects.hash(taxPpm, defaultPlayerLimit, defaultRegionLimit,
                hologramBudget, hologramRadius, maxTradeStacks, quoteTtlSeconds);
    }
}
