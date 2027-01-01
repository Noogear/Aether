package com.aether.shop.domain;

/** 固定基价保留完整 long 精度。 */
public enum Flat implements PricingCurve {
    INSTANCE;

    @Override public double factor(double stock, Frame frame) { return 1; }
    @Override public double integral(double low, double high, Frame frame) { return high - low; }
}
