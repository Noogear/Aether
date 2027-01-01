package com.aether.shop.domain;

import com.aether.core.math.SeedMath;

/** 固定种子相同窗口只产生一个价格。 */
public record FloatWindow(Bounds bounds, RotationWindow window, long seed) implements PricingCurve {
    @Override public long expires(long now) { return window.at(now).end(); }

    @Override public double factor(double stock, Frame frame) {
        double roll = SeedMath.unit(SeedMath.mix(window.at(frame.now).start() ^ seed));
        return bounds.min() + (bounds.max() - bounds.min()) * roll;
    }

    @Override public double integral(double low, double high, Frame frame) {
        return (high - low) * factor(low, frame);
    }
}
