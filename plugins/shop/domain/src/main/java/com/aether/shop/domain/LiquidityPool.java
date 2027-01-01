package com.aether.shop.domain;

import com.aether.core.math.MoneyMath128;

import static com.aether.core.math.MoneyMath128.Rounding.*;

/** 把可交付的整数库存与定价使用的虚拟库存分开。连续模型只影响价格。 */
public record LiquidityPool(PricingCurve curve, double median, long shortageMs, long surplusMs) {
    /** 无半衰期的池直接使用可交付库存。 */
    public LiquidityPool(PricingCurve curve, double median) {
        this(curve, median, 0, 0);
    }
    public LiquidityPool {
        if (shortageMs < 0 || surplusMs < 0 || (shortageMs == 0) != (surplusMs == 0)) {
            throw new IllegalArgumentException("Both stock half-lives must be positive or disabled");
        }
        if (!Double.isFinite(median) || median <= 0) throw new IllegalArgumentException("Invalid median");
    }

    /** 跨过半衰期只恢复定价库存，不补充可交付物品。 */
    public static double effectiveStock(double stock, double median, long elapsed, long shortageMs, long surplusMs) {
        if (shortageMs <= 0 || surplusMs <= 0) throw new IllegalArgumentException("Invalid half-life");
        if (elapsed <= 0) return stock;
        return median + (stock - median) * Math.pow(0.5, (double) elapsed / (stock < median ? shortageMs : surplusMs));
    }

    /** 仅在读价时按经过的时间衰减，上次定价偏移随库存版本一起保存。 */
    public double offset(long stock, double previous, long sampled, long now) {
        if (shortageMs == 0 || sampled == 0) return 0;
        return effectiveStock(stock + previous, median, now - sampled, shortageMs, surplusMs) - stock;
    }

    public long price(long unit, int scale, long stock, long quantity, boolean buy, PricingCurve.Frame frame) {
        return price(unit, scale, stock, quantity, buy, frame, 0);
    }

    public long price(long unit, int scale, long stock, long quantity, boolean buy, PricingCurve.Frame frame, double offset) {
        if (unit <= 0 || quantity <= 0 || stock < 0) throw new IllegalArgumentException("Invalid quantity or stock");
        long end = buy ? stock - quantity : Math.addExact(stock, quantity);
        if (buy && end < curve.minimum()) throw new IllegalArgumentException("Insufficient stock");
        if (curve == Flat.INSTANCE) return Math.multiplyExact(unit, quantity);
        return dynamic(unit, scale, stock + offset, buy, frame, end + offset);
    }

    private long dynamic(long unit, int scale, double stock, boolean buy, PricingCurve.Frame frame, double end) {
        if (Math.max(stock, end) > 1L << 53 || unit > 1L << 53) throw new ArithmeticException("Inexact dynamic input");
        frame.base = (double) unit / MoneyMath128.pow10(scale);
        double low = Math.min(stock, end);
        double high = Math.max(stock, end);
        double min = curve.minimum();
        double total = high > min ? curve.integral(Math.max(min, low), high, frame) : 0;
        if (low < min) total += (Math.min(high, min) - low) * curve.factor(min, frame);
        double value = total * unit;
        if (!(value > 0 && value <= 0x1.0p53)) throw new ArithmeticException("Invalid dynamic price");
        return MoneyMath128.fromDouble(value, 0, buy ? CEIL : FLOOR);
    }
}
