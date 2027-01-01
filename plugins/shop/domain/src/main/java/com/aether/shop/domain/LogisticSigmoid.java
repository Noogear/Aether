package com.aether.shop.domain;

import org.jspecify.annotations.Nullable;

import java.util.Objects;

/** 上下限确定的逻辑斯蒂曲线。当上下限跨越基准 1.0 时，预计算拐点偏移使中位库存严格锚定倍率 1.0。 */
public final class LogisticSigmoid implements PricingCurve {
    private final Bounds bounds;
    private final double elasticity;
    private final double shift;

    public LogisticSigmoid(Bounds bounds, double elasticity) {
        this.bounds = Objects.requireNonNull(bounds, "bounds");
        if (!Double.isFinite(elasticity) || elasticity < 0) throw new IllegalArgumentException("Elasticity");
        if (bounds.min() != bounds.max() && !(bounds.min() < 1.0 && bounds.max() > 1.0)) {
            throw new IllegalArgumentException("LogisticSigmoid bounds must straddle 1.0: " + bounds);
        }
        this.elasticity = elasticity;
        this.shift = bounds.min() == bounds.max() ? 0.0 : Math.log((bounds.max() - 1.0) / (1.0 - bounds.min()));
    }

    public Bounds bounds() { return bounds; }
    public double elasticity() { return elasticity; }

    @Override public double factor(double stock, Frame frame) {
        double x = elasticity * (stock / frame.median - 1.0) + shift;
        double inv = x >= 0 ? Math.exp(-x) / (1.0 + Math.exp(-x)) : 1.0 / (1.0 + Math.exp(x));
        return bounds.min() + (bounds.max() - bounds.min()) * inv;
    }

    @Override public double integral(double low, double high, Frame frame) {
        double rate = elasticity / frame.median;
        if (rate == 0.0 || bounds.min() == bounds.max()) return (high - low) * factor(low, frame);
        double uLow = rate * (low - frame.median) + shift;
        double uHigh = rate * (high - frame.median) + shift;
        double area = integrateSigmoid(uLow, uHigh, high - low, rate);
        return bounds.min() * (high - low) + (bounds.max() - bounds.min()) * area;
    }

    private static double integrateSigmoid(double uLow, double uHigh, double span, double rate) {
        if (uLow >= 0.0) return (log1pExp(-uLow) - log1pExp(-uHigh)) / rate;
        if (uHigh <= 0.0) return span - (log1pExp(uHigh) - log1pExp(uLow)) / rate;
        return (-uLow + log1pExp(uLow) - log1pExp(-uHigh)) / rate;
    }

    private static double log1pExp(double nonPositive) {
        return Math.log1p(Math.exp(nonPositive));
    }

    @Override public boolean equals(@Nullable Object other) {
        return other instanceof LogisticSigmoid that
                && bounds.equals(that.bounds)
                && Double.compare(elasticity, that.elasticity) == 0;
    }

    @Override public int hashCode() { return Objects.hash(bounds, elasticity); }

    @Override public String toString() {
        return "LogisticSigmoid[bounds=" + bounds + ", elasticity=" + elasticity + ']';
    }
}
