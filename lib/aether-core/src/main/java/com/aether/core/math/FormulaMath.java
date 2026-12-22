package com.aether.core.math;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Package-private scalar math runtime helpers invoked by compile-time constant folding
 * and bytecode-compiled hidden classes within {@code com.aether.core.math}.
 */
final class FormulaMath {

    private static final double LN2 = Math.log(2.0D);
    private static final double SAFE_EPSILON = 1.0e-12D;

    private FormulaMath() {}

    static boolean isTruthy(double v) {
        return v != 0.0D && !Double.isNaN(v);
    }

    static double orDefault(double value, double fallback) {
        return Double.isNaN(value) ? fallback : value;
    }

    static double roundHalfUp(double a) {
        return Double.isFinite(a) ? Math.floor(a + 0.5D) : a;
    }

    static double log2(double x) {
        return Math.log(x) / LN2;
    }

    static double logBase(double base, double x) {
        return Math.log(x) / Math.log(base);
    }

    static double safeLogBase(double base, double x) {
        return safeDiv(Math.log(x), Math.log(base));
    }

    static double saturate(double x) {
        return Math.max(0.0D, Math.min(1.0D, x));
    }

    static double step(double edge, double x) {
        return x >= edge ? 1.0D : 0.0D;
    }

    static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    static double lerp(double a, double b, double t) {
        return Math.fma(b - a, t, a);
    }

    static double smoothstep(double x) {
        double t = saturate(x);
        return t * t * (3.0D - 2.0D * t);
    }

    static double smoothstep(double edge0, double edge1, double x) {
        double span = edge1 - edge0;
        if (Math.abs(span) < SAFE_EPSILON) {
            return x >= edge0 ? 1.0D : 0.0D;
        }
        return smoothstep((x - edge0) / span);
    }

    static double map(double x, double inMin, double inMax, double outMin, double outMax) {
        return outMin + (outMax - outMin) * ((x - inMin) / (inMax - inMin));
    }

    static double safeMap(double x, double inMin, double inMax, double outMin, double outMax) {
        return outMin + (outMax - outMin) * safeDiv(x - inMin, inMax - inMin);
    }

    static double safeDiv(double a, double b) {
        return Math.abs(b) < SAFE_EPSILON ? 0.0D : a / b;
    }

    static double safeMod(double a, double b) {
        return Math.abs(b) < SAFE_EPSILON ? 0.0D : a % b;
    }

    static double safeSqrt(double a) {
        return a <= 0.0D ? 0.0D : Math.sqrt(a);
    }

    static double rand0() {
        return ThreadLocalRandom.current().nextDouble();
    }

    static double rand1(double max) {
        return ThreadLocalRandom.current().nextDouble() * max;
    }

    static double rand2(double min, double max) {
        return Math.fma(max - min, ThreadLocalRandom.current().nextDouble(), min);
    }
}
