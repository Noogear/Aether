package com.aether.shop.domain;

import com.aether.core.math.BoundFormula;

import java.util.Map;

/** 配置加载期绑定变量，运行期使用同一交易独占的帧。表达式返回该币种的单价。 */
public final class FormulaPricingCurve implements PricingCurve {
    private final BoundFormula<Frame> formula;
    private final Bounds bounds;
    private final boolean requiresStage;
    private static final Map<String, BoundFormula.DoubleInput<Frame>> INPUTS = Map.of(
            "base", f -> f.base, "stock", f -> f.stock, "median", f -> f.median, "online", f -> f.online,
            "phase", FormulaPricingCurve::stage, "buy_player", f -> f.buyPlayer, "sell_player", f -> f.sellPlayer,
            "buy_server", f -> f.buyServer, "sell_server", f -> f.sellServer);

    private static double stage(Frame frame) {
        if (frame.phase < 0) throw new IllegalArgumentException("Progress unavailable");
        return frame.phase;
    }

    public FormulaPricingCurve(String expression, Bounds bounds) {
        if (expression.isBlank()) throw new IllegalArgumentException("Missing price formula");
        this.bounds = bounds;
        var used = new java.util.HashSet<String>();
        formula = BoundFormula.bind(expression, 0, false, Map.of(), (name, constants) -> {
            used.add(name);
            var reader = INPUTS.get(name);
            if (reader == null) throw new IllegalArgumentException("Unknown price variable " + name);
            return reader;
        });
        requiresStage = used.contains("phase");
    }

    @Override public boolean requiresStage() { return requiresStage; }

    /** 公式可能引用玩家进度或私有额度，只有具名询价才可求值。 */
    @Override public boolean publicPrice() { return false; }

    @Override public double factor(double stock, Frame frame) {
        frame.stock = stock;
        var value = formula.eval(frame);
        if (value <= 0) throw new ArithmeticException("Non-positive formula result");
        return bounds.limit(value / frame.base);
    }
}
