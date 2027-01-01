package com.aether.shop.domain;

import com.aether.core.math.MoneyMath128;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;

/** 离线按小时模拟玩家买卖，价格、半衰期回归、阶梯衰减与税均通过正式交易算法计算。 */
public final class EconomySimulator {
    private EconomySimulator() {}

    /** 大额玩家按比例分配，零占比不产生大额玩家。 */
    public record Scenario(int players, int hours, double whaleShare, long seed, long stock, int taxPpm) {
        public Scenario {
            if (players < 1 || hours < 1 || stock < 0 || !(whaleShare >= 0 && whaleShare <= 1)
                    || taxPpm < 0 || taxPpm >= MoneyMath128.PPM_ONE) {
                throw new IllegalArgumentException("Invalid scenario");
            }
        }
    }

    /** 单一副币在模拟期内累计产生的阶梯溢出总额（最小单位）。 */
    public record Overflow(String currency, long amount) {}

    /** 完整模拟结果：货币净流入/流出、小时末库存分位数、阶梯副币溢出与期末虚拟库存偏移。 */
    public record Result(long income, long expenses, long p10, long p50, long p90,
                         List<Overflow> overflow, double finalOffset) {
        public Result {
            overflow = List.copyOf(overflow);
        }
    }

    private static final class State {
        long stock;
        long income;
        long expenses;
        double offset;
        String[] overflowKeys = new String[4];
        long[] overflowTotals = new long[4];
        int overflowCount;

        State(long initialStock) { this.stock = initialStock; }

        void addOverflow(String coin, long amount) {
            for (int i = 0; i < overflowCount; i++) {
                if (overflowKeys[i].equals(coin)) {
                    overflowTotals[i] = MoneyMath128.saturatingAdd(overflowTotals[i], amount);
                    return;
                }
            }
            if (overflowCount == overflowTotals.length) {
                int grown = overflowTotals.length * 2;
                overflowKeys = Arrays.copyOf(overflowKeys, grown);
                overflowTotals = Arrays.copyOf(overflowTotals, grown);
            }
            overflowKeys[overflowCount] = coin;
            overflowTotals[overflowCount++] = amount;
        }

        List<Overflow> overflows() {
            var list = new ArrayList<Overflow>(overflowCount);
            for (int i = 0; i < overflowCount; i++) list.add(new Overflow(overflowKeys[i], overflowTotals[i]));
            return List.copyOf(list);
        }
    }

    public static Result simulate(Scenario run, LiquidityPool pool, long buy, long sell, int scale,
                                  @Nullable ProgressiveSellSchedule schedule, int stage) {
        var rng = new SplittableRandom(run.seed());
        var state = new State(run.stock());
        long[] samples = new long[run.hours()];
        long[] dailyUsed = schedule == null ? null : new long[run.players()];
        int whales = (int) (run.players() * run.whaleShare());
        for (int hour = 0; hour < run.hours(); hour++) {
            if (dailyUsed != null && hour % 24 == 0) Arrays.fill(dailyUsed, 0L);
            if (hour > 0 && pool.shortageMs() > 0) {
                state.offset = LiquidityPool.effectiveStock(state.stock + state.offset, pool.median(),
                        3_600_000L, pool.shortageMs(), pool.surplusMs()) - state.stock;
            }
            var context = new PricingCurve.Frame(pool.median(), hour * 3_600_000L, run.players(), stage, 0, 0, 0, 0);
            stepHour(rng, run, pool, buy, sell, scale, whales, schedule, dailyUsed, context, state);
            samples[hour] = state.stock;
        }
        Arrays.sort(samples);
        return new Result(state.income, state.expenses, samples[run.hours() / 10], samples[run.hours() / 2],
                samples[(int) (run.hours() * 9L / 10)], state.overflows(), state.offset);
    }

    private static void stepHour(SplittableRandom rng, Scenario run, LiquidityPool pool, long buy, long sell, int scale,
                                 int whales, @Nullable ProgressiveSellSchedule schedule, long @Nullable [] dailyUsed,
                                 PricingCurve.Frame context, State state) {
        for (int player = 0; player < run.players(); player++) {
            int count = rng.nextInt(1, player < whales ? 65 : 5);
            boolean buying = rng.nextBoolean() && state.stock - count >= pool.curve().minimum();
            long base = pool.price(buying ? buy : sell, scale, state.stock, count, buying, context, state.offset);
            if (base == 0) continue;
            long settled = settlePrice(base, buying, run.taxPpm(), schedule, dailyUsed, player, state);
            state.stock += buying ? -count : count;
            if (buying) state.expenses = MoneyMath128.saturatingAdd(state.expenses, settled);
            else state.income = MoneyMath128.saturatingAdd(state.income, settled);
        }
    }

    private static long settlePrice(long base, boolean buying, int taxPpm, @Nullable ProgressiveSellSchedule schedule,
                                    long @Nullable [] dailyUsed, int player, State state) {
        if (buying || schedule == null || dailyUsed == null) {
            return TradePrice.calculate(base, MoneyMath128.BPS_ONE, taxPpm, buying).net();
        }
        long retained = schedule.apply(dailyUsed[player], base, state::addOverflow);
        dailyUsed[player] = MoneyMath128.saturatingAdd(dailyUsed[player], base);
        return retained == 0 ? 0 : TradePrice.calculate(retained, MoneyMath128.BPS_ONE, taxPpm, false).net();
    }
}
