package com.aether.shop.domain;

import com.aether.core.math.MoneyMath128;
import com.aether.core.math.MoneyMath128.Rounding;

/** 价格与税额按整笔数量核算。超出货币范围、非正到手额均拒绝报价。 */
public record TradePrice(long gross, long tax, long net) {
    public static final int MIN_FACTOR_BPS = 100;
    public static final int MAX_FACTOR_BPS = 100_000;

    public static TradePrice calculate(long subtotal, int bps, int taxPpm, boolean buy) {
        if (subtotal <= 0 || bps < MIN_FACTOR_BPS || bps > MAX_FACTOR_BPS
                || taxPpm < 0 || taxPpm >= MoneyMath128.PPM_ONE) {
            throw new IllegalArgumentException("Invalid trade terms");
        }
        long gross = MoneyMath128.multiplyBps(subtotal, bps, buy ? Rounding.CEIL : Rounding.FLOOR);
        long tax = MoneyMath128.multiplyPpm(gross, taxPpm, Rounding.FLOOR);
        long net = buy ? Math.addExact(gross, tax) : gross - tax;
        if (net <= 0) throw new IllegalArgumentException("Zero price");
        return new TradePrice(gross, tax, net);
    }
}
