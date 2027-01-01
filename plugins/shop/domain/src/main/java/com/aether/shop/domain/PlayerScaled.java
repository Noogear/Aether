package com.aether.shop.domain;

/** 人数倍率使用取样时的在线人数，可包裹库存曲线。 */
public record PlayerScaled(PricingCurve delegate, double reference, double exponent, Bounds bounds) implements PricingCurve {
    public PlayerScaled {
        if (!Double.isFinite(reference) || reference <= 0 || !Double.isFinite(exponent)) {
            throw new IllegalArgumentException("Invalid player scaling");
        }
    }

    private double multiplier(Frame frame) {
        return bounds.limit(Math.pow(Math.max(1, frame.online) / reference, exponent));
    }

    @Override public boolean requiresStage() { return delegate.requiresStage(); }
    @Override public boolean publicPrice() { return delegate.publicPrice(); }
    @Override public int minimum() { return delegate.minimum(); }
    @Override public long expires(long now) { return delegate.expires(now); }
    @Override public double factor(double stock, Frame frame) { return multiplier(frame) * delegate.factor(stock, frame); }
    @Override public double integral(double low, double high, Frame frame) {
        return multiplier(frame) * delegate.integral(low, high, frame);
    }
}
