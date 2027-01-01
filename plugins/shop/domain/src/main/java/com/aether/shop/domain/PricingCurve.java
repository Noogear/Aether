package com.aether.shop.domain;

import com.aether.core.math.BoundFormula;

/** 曲线给出相对于目录基价的倍率。相同库存区间的双向交易使用同一积分。 */
public interface PricingCurve {
    /** 每次求价独占一个求值帧，每个采样点只更新库存。 */
    final class Frame extends BoundFormula.Frame {
        final double median, online, phase, buyPlayer, sellPlayer, buyServer, sellServer;
        final long now;
        double stock;
        double base;

        public Frame(double median, long now, int online, int phase, long buyPlayer, long sellPlayer,
                     long buyServer, long sellServer) {
            if (!(median > 0) || !Double.isFinite(median) || online < 0) throw new IllegalArgumentException("Market frame");
            this.median = median;
            this.now = now;
            this.online = online;
            this.phase = phase;
            this.buyPlayer = buyPlayer;
            this.sellPlayer = sellPlayer;
            this.buyServer = buyServer;
            this.sellServer = sellServer;
        }
    }

    /** 非有限值一律报错，边界内按指定上下限执行。 */
    record Bounds(double min, double max) {
        public Bounds {
            if (!(min > 0 && max >= min && Double.isFinite(max))) throw new IllegalArgumentException("Curve bounds");
        }

        double limit(double value) {
            if (!Double.isFinite(value)) throw new ArithmeticException("Non-finite price");
            return Math.clamp(value, min, max);
        }
    }

    double factor(double stock, Frame frame);

    default boolean requiresStage() { return false; }
    default boolean publicPrice() { return true; }
    default int minimum() { return 0; }
    default long expires(long now) { return Long.MAX_VALUE; }

    default double integral(double low, double high, Frame frame) {
        int segments = Math.clamp((int) Math.ceil(4 * (high - low) / frame.median), 1, 16);
        double half = (high - low) / (2 * segments);
        double sum = 0;
        for (int i = 0; i < segments; i++) {
            double mid = low + (2 * i + 1) * half;
            double a = half * 0.8611363115940526;
            double b = half * 0.3399810435848563;
            sum += 0.34785484513745385 * (factor(mid - a, frame) + factor(mid + a, frame))
                    + 0.6521451548625461 * (factor(mid - b, frame) + factor(mid + b, frame));
        }
        return sum * half;
    }
}
