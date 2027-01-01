package com.aether.shop.domain;

/** 指数曲线按库存偏离中位数的比例变化。 */
public record ExponentialAmm(Bounds bounds, double elasticity) implements PricingCurve {
    public ExponentialAmm {
        if (!Double.isFinite(elasticity) || elasticity < 0) throw new IllegalArgumentException("Elasticity");
    }

    @Override public double factor(double stock, Frame frame) {
        return bounds.limit(Math.exp(elasticity * (1 - stock / frame.median)));
    }

    @Override public double integral(double low, double high, Frame frame) {
        double rate = elasticity / frame.median;
        if (rate == 0) return (high - low) * bounds.limit(1);
        double a = Math.clamp(frame.median - Math.log(bounds.max()) / rate, low, high);
        double b = Math.clamp(frame.median - Math.log(bounds.min()) / rate, a, high);
        double middle = b == a ? 0 : factor(a, frame) * -Math.expm1(-rate * (b - a)) / rate;
        return bounds.max() * (a - low) + middle + bounds.min() * (high - b);
    }
}
