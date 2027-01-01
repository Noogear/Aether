package com.aether.sky.addon.bank;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlLoader;
import com.aether.core.math.MoneyMath128;
import com.aether.sky.api.SkyService;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;

import java.time.Instant;
import java.time.ZoneId;

record BankConfig(long capacity, long vipBonus, long notifyAbove, Object2LongMap<String> daily,
                  int machineTaxPpm, int tenantRentPpm, BankConfig.Interest interest, Upkeep upkeep, Policy policy) {
    BankConfig {
        if (vipBonus > Long.MAX_VALUE - capacity) throw new IllegalArgumentException("Treasury capacity overflow");
    }

    long personalIncome(com.aether.gameplay.economy.LedgerRoutingPolicy.RoutingRequest request,
                        com.aether.sky.api.Island island, SkyService sky) {
        int rate = switch (request.context().channel()) {
            case MINION, CHEST_SELL -> machineTaxPpm();
            case SHOP -> island.sameIsland(sky.member(request.ownerId())) ? 0 : tenantRentPpm();
            case ADMIN, PAY, AUCTION, QUEST, ISLAND_BANK, VAULT, SYSTEM, BLACK_MARKET, PLAYER_SHOP, BUY_ORDER, REFUND -> 0;
        };
        return request.amountMinor() - MoneyMath128.multiplyPpm(request.amountMinor(), rate, MoneyMath128.Rounding.FLOOR);
    }

    static final int MANAGER_TIER_PRIORITY = 500;
    static final int MEMBER_TIER_PRIORITY = 100;

    record Interest(long threshold, int basePpm, int excessPpm, boolean enabled, long maximum, int hours, int activeDays) {
        long yieldMinor(long amount) {
            if (!enabled) return 0L;
            long first = Math.min(amount, threshold);
            return Math.min(maximum, MoneyMath128.multiplyPpm(first, basePpm, MoneyMath128.Rounding.FLOOR)
                    + MoneyMath128.multiplyPpm(amount - first, excessPpm, MoneyMath128.Rounding.FLOOR));
        }

        boolean eligible(long last, long now) {
            return enabled && (activeDays == 0 || last > 0 && now - last <= 86_400_000L * activeDays);
        }
    }
    enum Delete { REFUND_OWNER, DESTROY }
    record Policy(ZoneId zone, Object2LongMap<String> withdrawals, Delete onDelete) {
        static final Policy DEFAULT = new Policy(ZoneId.of("UTC"), Object2LongMaps.emptyMap(), Delete.REFUND_OWNER);
        long day(long now) { return Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay(); }
    }

    record Upkeep(long base, long perSizeChunk) {
        long charge(long balance, int sizeChunks) {
            if (balance <= base || perSizeChunk > (balance - base) / sizeChunks) return balance;
            return base + perSizeChunk * sizeChunks;
        }
    }

    static final YamlCodec<Interest> INTEREST_CODEC = YamlCodec.record(
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("threshold", 1_000_000L),
            YamlCodec.intRange(0, 999_999).optional("base-ppm", 500),
            YamlCodec.intRange(0, 999_999).optional("excess-ppm", 100),
            YamlCodec.BOOL.optional("enabled", true),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("max-interest", Long.MAX_VALUE),
            YamlCodec.intRange(1, 8760).optional("interval-hours", 24),
            YamlCodec.intRange(0, 36500).optional("activity-days", 0), Interest::new);
    private static final YamlCodec<Object2LongMap<String>> BUDGETS = YamlCodec
            .mapOf(YamlCodec.longRange(0L, Long.MAX_VALUE))
            .map(values -> Object2LongMaps.unmodifiable(new Object2LongOpenHashMap<>(values)));
    static final YamlCodec<Policy> POLICY = YamlCodec.mapping("Expected treasury policy", r ->
            new Policy(ZoneId.of(r.opt("daily-budget-reset-timezone", YamlCodec.NON_BLANK_STRING, "UTC")),
                    r.opt("daily-withdrawal", BUDGETS, Object2LongMaps.emptyMap()),
                    r.opt("on-island-delete", YamlCodec.enumOf(Delete.class), Delete.REFUND_OWNER)));

    static final YamlCodec<BankConfig> CODEC = YamlCodec.record(
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("capacity", 10_000_000L),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("vip-bonus", 0L),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("notify-above", 100_000L),
            BUDGETS.optionalFrom("daily", YamlLoader.loadResource(BankConfig.class, "/config.yml")),
            YamlCodec.intRange(0, 999_999).optional("machine-tax-ppm", 50_000),
            YamlCodec.intRange(0, 999_999).optional("tenant-rent-ppm", 100_000),
            INTEREST_CODEC.optional("interest", new Interest(1_000_000L, 500, 100, true, Long.MAX_VALUE, 24, 0)),
            YamlCodec.record(
                    YamlCodec.longRange(0L, Long.MAX_VALUE).optional("base", 100L),
                    YamlCodec.longRange(0L, Long.MAX_VALUE).optional("per-size-chunk", 0L),
                    Upkeep::new).optional("upkeep", new Upkeep(100L, 0L)),
            POLICY.optional("treasury", Policy.DEFAULT), BankConfig::new);

    long withdrawalLimit(SkyService.TemplateRank rank) {
        return resolveDailyLimit(policy.withdrawals.isEmpty() ? daily : policy.withdrawals, rank);
    }

    static long resolveDailyLimit(Object2LongMap<String> budgets, SkyService.TemplateRank rank) {
        // Limits are nonnegative. An explicit zero must never inherit a higher limit.
        long exact = budgets.getOrDefault(rank.template(), -1L);
        if (exact >= 0) return exact;
        if (rank.priority() >= MANAGER_TIER_PRIORITY) {
            long manager = budgets.getOrDefault("manager", -1L);
            if (manager >= 0) return manager;
        }
        if (rank.priority() >= MEMBER_TIER_PRIORITY) {
            long member = budgets.getOrDefault("member", -1L);
            if (member >= 0) return member;
        }
        return budgets.getOrDefault("default", 0L);
    }
}
