package com.aether.shop.domain;

/** 保留一个库存单位，区间中部用对数积分。 */
public record Hyperbolic(Bounds bounds) implements PricingCurve {
    @Override public int minimum() { return 1; }

    @Override public double factor(double stock, Frame frame) {
        return bounds.limit(frame.median / stock);
    }

    @Override public double integral(double low, double high, Frame frame) {
        if (low <= 0 || high < low) throw new IllegalArgumentException("Hyperbolic stock interval must be positive");
        double a = Math.clamp(frame.median / bounds.max(), low, high);
        double b = Math.clamp(frame.median / bounds.min(), a, high);
        return bounds.max() * (a - low) + frame.median * Math.log1p((b - a) / a) + bounds.min() * (high - b);
    }
}
