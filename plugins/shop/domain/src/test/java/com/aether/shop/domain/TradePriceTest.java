package com.aether.shop.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class TradePriceTest {
    @Test void roundsTheWholeOrderAndPreservesTax() {
        assertEquals(new TradePrice(101, 5, 96), TradePrice.calculate(101, 10_000, 50_000, false));
        assertEquals(2, TradePrice.calculate(3, 5_000, 0, true).net());
        assertEquals(1, TradePrice.calculate(3, 5_000, 0, false).net());
        assertThrows(IllegalArgumentException.class, () -> TradePrice.calculate(1, 100, 0, false));
        assertThrows(ArithmeticException.class, () -> TradePrice.calculate(Long.MAX_VALUE, 10_000, 1, true));
        assertThrows(ArithmeticException.class, () -> new LiquidityPool(Flat.INSTANCE, 1).price(Long.MAX_VALUE, 0, 0, 2,
                false, new PricingCurve.Frame(1, 0, 1, 0, 0, 0, 0, 0), 0));
    }
}
