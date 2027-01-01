package com.aether.shop.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class PricingTest {
    private final PricingCurve.Bounds bounds = new PricingCurve.Bounds(0.5, 2);
    private final PricingCurve.Frame frame = new PricingCurve.Frame(100, 0, 20, 3, 1, 2, 3, 4);

    @Test void allCurvesValueSameIntervalAndDoNotRoundTripForProfit() {
        for (var curve : List.of(Flat.INSTANCE, new ExponentialAmm(bounds, 2), new Hyperbolic(bounds),
                new LogisticSigmoid(bounds, 2), new FloatWindow(bounds, RotationWindow.parse("1h", ZoneId.of("UTC")), 7),
                new PlayerScaled(Flat.INSTANCE, 10, .5, bounds),
                new FormulaPricingCurve("base * (median / stock) + (buy_player + sell_player + buy_server + sell_server + phase + online) / 1000", bounds))) {
            var pool = new LiquidityPool(curve, 100);
            long buy = pool.price(101, 2, 120, 30, true, frame, 0);
            long sell = pool.price(101, 2, 90, 30, false, frame, 0);
            assertTrue(buy >= sell && buy - sell <= 1, curve.toString());
        }
        assertThrows(IllegalArgumentException.class, () -> new FormulaPricingCurve("unknown + 1", bounds));
        assertThrows(IllegalArgumentException.class, () -> new LiquidityPool(new Hyperbolic(bounds), 100)
                .price(1, 0, 3, 3, true, frame, 0));
        assertThrows(IllegalArgumentException.class, () -> new Hyperbolic(bounds).integral(0, 10, frame));
        assertThrows(ArithmeticException.class, () -> new LiquidityPool(new ExponentialAmm(bounds, 1), 100)
                .price(Long.MAX_VALUE, 0, 3, 1, true, frame, 0));
        assertEquals(Long.MAX_VALUE, new LiquidityPool(Flat.INSTANCE, 100).price(Long.MAX_VALUE, 0, 3, 1, true, frame, 0));
        assertEquals(75, LiquidityPool.effectiveStock(50, 100, 1000, 1000, 2000));
    }

    @Test void windowsSeparateClockDurationFromCivilTime() {
        var zone = ZoneId.of("America/New_York");
        var spring = Instant.parse("2026-03-08T13:00:00Z").toEpochMilli();
        var daily = RotationWindow.parse("daily", zone).at(spring);
        assertEquals(23 * 3600000L, daily.end() - daily.start());
        var fixed = RotationWindow.parse("24h", zone).at(spring);
        assertEquals(24 * 3600000L, fixed.end() - fixed.start());
        assertEquals(daily, RotationWindow.parse("cron:0 0 * * *", zone).at(spring));
        var fall = Instant.parse("2026-11-01T05:30:00Z").toEpochMilli();
        assertEquals(fall + 3600000L, RotationWindow.parse("cron:0 30 1 * * *", zone).at(fall).end());
        var asia = RotationWindow.parse("daily", ZoneId.of("Asia/Shanghai"));
        assertEquals(Instant.parse("2026-03-08T16:00:00Z").toEpochMilli(), asia.at(spring).end());
        for (var value : List.of("", "0ms", "-5ms", "cron:61 * * * *")) {
            assertThrows(IllegalArgumentException.class, () -> RotationWindow.parse(value, zone));
        }
    }

    @Test void trendsExpireEvenWithoutTradesAndEmaIgnoresClockReversal() {
        var ring = new PoolMetricsRing();
        long hour = 3600000L;
        ring.add(1, true, 10);
        ring.add(hour, false, 8);
        assertEquals(5, ring.volume(24 * hour + hour / 2, true));
        assertEquals(0, ring.volume(25 * hour, true));
        assertEquals(0, ring.volume(26 * hour, false));
        var ema = new TimeDecayedEma();
        assertEquals(20, ema.sample(1, 20));
        assertEquals(20, ema.sample(1, 100));
        assertEquals(20, ema.sample(0, 100));
        assertEquals(20 + 80 * (1 - Math.exp(-1)), ema.sample(24 * hour + 1, 100), 1e-8);
    }

    @Test void allOverflowCurrenciesSurviveRateAndScaleChanges() {
        var tiers = List.of(new ProgressiveSellSchedule.Bracket(100, 1_000_000, null, 0, 0),
                new ProgressiveSellSchedule.Bracket(300, 500_000, "dust", 0, 2_000_000),
                new ProgressiveSellSchedule.Bracket(Long.MAX_VALUE, 0, "gem", 3, 500_000));
        var schedule = new ProgressiveSellSchedule("coins", 2, tiers);
        var other = new java.util.TreeMap<String, String>();
        assertEquals(150, schedule.apply(50, 450, (coin, value) -> other.put(coin, Long.toString(value))));
        assertEquals("2", other.get("dust"));
        assertEquals("1000", other.get("gem"));
        assertThrows(IllegalArgumentException.class, () -> new ProgressiveSellSchedule("coins", 2, tiers.reversed()));
        assertEquals(45, MaxSellSolver.maximum(Integer.MAX_VALUE, n -> n <= 45));
        assertEquals(0, MaxSellSolver.maximum(8, n -> false));
        var scenario = new EconomySimulator.Scenario(1, 24, 0, 42, 100, 0);
        var pool = new LiquidityPool(Flat.INSTANCE, 100);
        var result = EconomySimulator.simulate(scenario, pool, 1, 1, 0, null, 0);
        assertTrue(result.income() + result.expenses() <= 24 * 4);
        assertEquals(result, EconomySimulator.simulate(scenario, pool, 1, 1, 0, null, 0));
        assertThrows(IllegalArgumentException.class, () -> new EconomySimulator.Scenario(1, 24, 0, 1, 100, 1_000_000));
    }

    @Test void anchoredLogisticSigmoidHitsUnitAtMedianAndMatchesQuadrature() {
        var asymmetric = new PricingCurve.Bounds(0.5, 4.0);
        var curve = new LogisticSigmoid(asymmetric, 2.5);
        assertEquals(1.0, curve.factor(100, frame), 1e-12);
        assertTrue(curve.factor(50, frame) > 1.0 && curve.factor(50, frame) < 4.0);
        assertTrue(curve.factor(150, frame) < 1.0 && curve.factor(150, frame) > 0.5);
        assertThrows(IllegalArgumentException.class, () -> new LogisticSigmoid(new PricingCurve.Bounds(1.0, 2.0), 2.0));
        PricingCurve numerical = new PricingCurve() {
            @Override public double factor(double stock, Frame f) { return curve.factor(stock, f); }
        };
        assertEquals(numerical.integral(40, 160, frame), curve.integral(40, 160, frame), 1e-6);
        assertEquals(numerical.integral(120, 220, frame), curve.integral(120, 220, frame), 1e-6);
        var pool = new LiquidityPool(curve, 100);
        long buy = pool.price(100, 0, 110, 20, true, frame, 0);
        long sell = pool.price(100, 0, 90, 20, false, frame, 0);
        assertTrue(buy >= sell && buy - sell <= 1);
    }

    @Test void metricBucketsAndSimulatorCoverHalfLifeAndDynamicOverflow() {
        var ring = new PoolMetricsRing();
        long now = 30 * 3_600_000L;
        ring.add(now - 2 * 3_600_000L, true, 50);
        ring.add(now, false, 80);
        var buckets = ring.buckets(now, 12, 8);
        assertEquals(12, buckets.size());
        assertEquals(7, buckets.getLast().level());
        assertTrue(buckets.stream().anyMatch(b -> b.bought() == 50 && b.level() > 0));
        assertTrue(buckets.stream().anyMatch(b -> b.total() == 0 && b.level() == 0));

        var pool = new LiquidityPool(new Hyperbolic(bounds), 100, 12 * 3_600_000L, 24 * 3_600_000L);
        var tiers = new ProgressiveSellSchedule("coins", 0, List.of(
                new ProgressiveSellSchedule.Bracket(10, 1_000_000, null, 0, 0),
                new ProgressiveSellSchedule.Bracket(Long.MAX_VALUE, 500_000, "dust", 0, 500_000)));
        var result = EconomySimulator.simulate(new EconomySimulator.Scenario(4, 48, 0.25, 7, 100, 0),
                pool, 20, 15, 0, tiers, 2);
        assertFalse(result.overflow().isEmpty());
        assertEquals("dust", result.overflow().getFirst().currency());
        assertTrue(result.overflow().getFirst().amount() > 0);
        assertTrue(Double.isFinite(result.finalOffset()));
    }
}
