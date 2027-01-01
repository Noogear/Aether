package com.aether.shop.domain;

import java.util.Arrays;
import java.util.SplittableRandom;

/** 离线按小时模拟玩家买卖，价格与税均通过正式交易算法计算。 */
public final class EconomySimulator {
    private EconomySimulator() {}

    /** 大额玩家按比例分配，零占比不产生大额玩家。 */
    public record Scenario(int players, int hours, double whaleShare, long seed, long stock, int taxPpm) {
        public Scenario {
            if (players < 1 || hours < 1 || stock < 0 || !(whaleShare >= 0 && whaleShare <= 1)) {
                throw new IllegalArgumentException("Invalid scenario");
            }
        }
    }

    /** 货币净流入和流出均为最小单位，分位数为每小时结束时的可用库存。 */
    public record Result(long income, long expenses, long p10, long p50, long p90) {}

    public static Result simulate(Scenario run, LiquidityPool pool, long buy, long sell, int scale) {
        var rng = new SplittableRandom(run.seed());
        long stock = run.stock(), income = 0, expenses = 0;
        long[] samples = new long[run.hours()];
        int whales = (int) (run.players() * run.whaleShare());
        for (int hour = 0; hour < run.hours(); hour++) {
            var context = new PricingCurve.Frame(pool.median(), hour * 3_600_000L, run.players(), 0, 0, 0, 0, 0);
            for (int player = 0; player < run.players(); player++) {
                int count = rng.nextInt(1, player < whales ? 65 : 5);
                boolean buying = rng.nextBoolean() && stock - count >= pool.curve().minimum();
                long base = pool.price(buying ? buy : sell, scale, stock, count, buying, context);
                if (base == 0) continue;
                long price = TradePrice.calculate(base, 10_000, run.taxPpm(), buying).net();
                stock += buying ? -count : count;
                if (buying) expenses = Math.addExact(expenses, price);
                else income = Math.addExact(income, price);
            }
            samples[hour] = stock;
        }
        Arrays.sort(samples);
        return new Result(income, expenses, samples[run.hours() / 10], samples[run.hours() / 2],
                samples[(int) (run.hours() * 9L / 10)]);
    }
}
