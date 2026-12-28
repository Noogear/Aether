package com.aether.sky.addon.bank;

import com.aether.core.config.YamlCodec;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.sky.api.SkyService;

import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;

record BankConfig(long capacity, long vipBonus, long notifyAbove, Map<String, Long> daily,
                  int machineTaxPpm, int tenantRentPpm, BankConfig.Interest interest, Upkeep upkeep, Policy policy) {
    BankConfig {
        if (vipBonus > Long.MAX_VALUE - capacity) throw new IllegalArgumentException("Treasury capacity overflow");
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
    record Policy(ZoneId zone, Map<String, Long> withdrawals, Delete onDelete) {
        static final Policy DEFAULT = new Policy(ZoneId.of("UTC"), Map.of(), Delete.REFUND_OWNER);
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
    static final YamlCodec<Policy> POLICY = YamlCodec.mapping("Expected treasury policy", r ->
            new Policy(ZoneId.of(r.opt("daily-budget-reset-timezone", YamlCodec.NON_BLANK_STRING, "UTC")),
                    r.opt("daily-withdrawal", YamlCodec.mapOf(YamlCodec.longRange(0, Long.MAX_VALUE)), Map.of()),
                    r.opt("on-island-delete", YamlCodec.enumOf(Delete.class), Delete.REFUND_OWNER)));

    private static final Map<String, Long> DEFAULT_BUDGETS = Map.of(
            "owner", Long.MAX_VALUE, "manager", 200_000L, "member", 10_000L, "coop", 1_000L, "default", 0L);

    static final YamlCodec<BankConfig> CODEC = YamlCodec.record(
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("capacity", 10_000_000L),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("vip-bonus", 0L),
            YamlCodec.longRange(0L, Long.MAX_VALUE).optional("notify-above", 100_000L),
            YamlCodec.mapOf(YamlCodec.longRange(0L, Long.MAX_VALUE)).optional("daily", DEFAULT_BUDGETS),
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

    static long resolveDailyLimit(Map<String, Long> budgets, SkyService.TemplateRank rank) {
        Long exact = budgets.get(rank.template());
        if (exact != null) return exact;
        if (rank.priority() >= MANAGER_TIER_PRIORITY) {
            Long manager = budgets.get("manager");
            if (manager != null) return manager;
        }
        if (rank.priority() >= MEMBER_TIER_PRIORITY) {
            Long member = budgets.get("member");
            if (member != null) return member;
        }
        return budgets.getOrDefault("default", 0L);
    }
}
