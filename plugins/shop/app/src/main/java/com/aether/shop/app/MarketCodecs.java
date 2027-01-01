package com.aether.shop.app;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.math.MoneyMath128;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.shop.domain.*;
import org.jspecify.annotations.Nullable;

import java.time.ZoneId;

import static com.aether.core.config.YamlCodec.*;

final class MarketCodecs {
    private MarketCodecs() {}
    private enum Type { FLAT, EXPONENTIAL_AMM, LOGISTIC_SIGMOID, HYPERBOLIC, FLOAT_WINDOW, FORMULA, PLAYER_SCALED }
    private static final YamlCodec<Long> POSITIVE = longRange(1, Long.MAX_VALUE);
    private static final YamlCodec<RotationWindow> WINDOW = YamlCodec.record(NON_BLANK_STRING.required("period"),
            NON_BLANK_STRING.map(ZoneId::of).required("zone"), (value, zone) -> {
                var window = RotationWindow.parse(value, zone);
                window.at(System.currentTimeMillis());
                return window;
            });

    static final YamlCodec<LiquidityPool> MODEL = mapping("Expected pricing model", r -> {
        var median = r.req("median", doubleRange(Double.MIN_NORMAL, 0x1.0p53));
        var curve = curve(r);
        long shortage = r.opt("shortage-half-life-ms", POSITIVE, 0L);
        long surplus = r.opt("surplus-half-life-ms", POSITIVE, 0L);
        r.rejectUnknownKeys();
        return r.hasErrors() ? null : new LiquidityPool(curve, median, shortage, surplus);
    });

    private static @Nullable PricingCurve curve(YamlFieldReader r) {
        var type = r.req("type", enumOf(Type.class));
        if (type == null) return null;
        if (type == Type.FLAT) return Flat.INSTANCE;
        var min = r.req("min", DOUBLE);
        var max = r.req("max", DOUBLE);
        if (min == null || max == null) return null;
        var bounds = new PricingCurve.Bounds(min, max);
        return switch (type) {
            case EXPONENTIAL_AMM -> new ExponentialAmm(bounds, r.opt("elasticity", DOUBLE, 1.0));
            case LOGISTIC_SIGMOID -> new LogisticSigmoid(bounds, r.opt("elasticity", DOUBLE, 1.0));
            case HYPERBOLIC -> new Hyperbolic(bounds);
            case FORMULA -> {
                var expression = r.req("expression", NON_BLANK_STRING);
                yield expression == null ? null : new FormulaPricingCurve(expression, bounds);
            }
            case FLOAT_WINDOW -> new FloatWindow(bounds, r.req("window", WINDOW), r.opt("seed", LONG, 0L));
            case PLAYER_SCALED -> new PlayerScaled(r.opt("base", mapping("Expected curve", MarketCodecs::curve), Flat.INSTANCE),
                    r.opt("reference", DOUBLE, 1.0), r.opt("exponent", DOUBLE, 1.0), bounds);
            case FLAT -> Flat.INSTANCE;
        };
    }

    private static final YamlCodec<ShopCatalog.Rotation> ROTATION = YamlCodec.record(
            intRange(0, 9999).required("slot"), intRange(1, 10000).required("slots"),
            intRange(1, 10000).required("picks"), LONG.required("seed"), BOOL.required("black-market"),
            ShopCatalog.Rotation::new);

    static YamlCodec<ShopCatalog.Policy> policy(CurrencyRegistry registry) {
        var coin = NON_BLANK_STRING.validate(key -> registry.find(key) != null && registry.find(key).id().code().equals(key),
                "Unknown currency");
        YamlCodec<ProgressiveSellSchedule.Bracket> bracket = mapping("Expected sell tier", r -> {
            var until = r.opt("until", POSITIVE, Long.MAX_VALUE);
            var retain = r.req("retain-ppm", intRange(0, MoneyMath128.PPM_ONE));
            var other = r.optNullable("overflow", coin);
            int rate = other == null ? 0 : r.opt("rate-ppm", intRange(1, Integer.MAX_VALUE), MoneyMath128.PPM_ONE);
            r.rejectUnknownKeys();
            if (r.hasErrors()) return null;
            return new ProgressiveSellSchedule.Bracket(until, retain, other,
                    other == null ? 0 : registry.find(other).scale(), rate);
        });
        var schedule = YamlCodec.record(coin.required("currency"), listOf(bracket).required("tiers"),
                (primary, tiers) -> new ProgressiveSellSchedule(primary, registry.find(primary).scale(), tiers));
        return mapping("Expected limits", r -> {
            var window = r.req("window", WINDOW);
            long buy = r.opt("buy", longRange(0, Long.MAX_VALUE), Long.MAX_VALUE);
            long sell = r.opt("sell", longRange(0, Long.MAX_VALUE), Long.MAX_VALUE);
            var tiers = r.optNullable("progressive", schedule);
            var target = r.opt("contract-target", POSITIVE, 0L);
            var bonus = r.opt("contract-bonus-bps", intRange(0, 90_000), 0);
            var rotation = r.optNullable("rotation", ROTATION);
            var stageBonus = r.opt("stage-bonus-bps", intRange(0, MoneyMath128.BPS_ONE), 0);
            r.rejectUnknownKeys();
            return r.hasErrors() ? null : new ShopCatalog.Policy(window, buy, sell, tiers, target, bonus, rotation, stageBonus);
        });
    }
}
