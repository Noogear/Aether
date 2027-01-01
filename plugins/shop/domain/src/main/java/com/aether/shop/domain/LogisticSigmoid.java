package com.aether.shop.domain;

/** 上下限确定的逻辑斯蒂曲线。 */
public record LogisticSigmoid(Bounds bounds, double elasticity) implements PricingCurve {
    public LogisticSigmoid {
        if (!Double.isFinite(elasticity) || elasticity < 0) throw new IllegalArgumentException("Elasticity");
    }

    @Override public double factor(double stock, Frame frame) {
        return bounds.min() + (bounds.max() - bounds.min()) / (1 + Math.exp(elasticity * (stock / frame.median - 1)));
    }
}
