package com.aether.core.math;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class MoneyMath128Test {
    @Test
    void moneyMath128HandlesLargeProductsRoundingParsingAndFormatting() {
        long big = 90_000_000_000_000L;
        long tax = MoneyMath128.multiplyPpm(big, 10_000L, MoneyMath128.Rounding.HALF_UP);
        assertEquals(900_000_000_000L, tax);

        assertEquals("123.45", MoneyMath128.formatMinor(12345L, 2));
        assertEquals("-0.05", MoneyMath128.formatMinor(-5L, 2));
        assertEquals("42", MoneyMath128.formatMinor(42L, 0));

        assertEquals(150_000L, MoneyMath128.parseMinor("1.5k", 2));
        assertEquals(1_500L, MoneyMath128.parseMinor("1.5k", 0));
        assertEquals(123_400L, MoneyMath128.parseMinor("1.234k", 2));
        assertEquals(250L, MoneyMath128.parseMinor("2.5", 2));
        long[] split = MoneyMath128.splitProportional(100L, new long[]{1L, 1L, 1L});
        assertEquals(33L, split[0]);
        assertEquals(33L, split[1]);
        assertEquals(34L, split[2]);
        assertEquals(0L, MoneyMath128.splitProportional(0L, new long[]{1L, 2L})[0]);
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.splitProportional(10L, new long[]{0L, 0L}));
        assertEquals(0L, MoneyMath128.fromDouble(0.49999999999999994D, 0, MoneyMath128.Rounding.HALF_UP));
        assertThrows(ArithmeticException.class, () -> MoneyMath128.fromDouble((double) Long.MAX_VALUE, 0, MoneyMath128.Rounding.FLOOR));
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.parseMinor("-10", 2));
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.parseMinor("1.-5", 2));
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.parseMinor(".", 2));
        assertThrows(IllegalArgumentException.class, () -> MoneyMath128.parseMinor("1.234", 2));
    }

    @Test
    void moneyMathSaturatingAddAndUtcEpochDayStayExact() {
        assertEquals(Long.MAX_VALUE, MoneyMath128.saturatingAdd(Long.MAX_VALUE - 5, 10));
        assertEquals(Long.MIN_VALUE, MoneyMath128.saturatingAdd(Long.MIN_VALUE + 5, -10));
        assertEquals(42L, MoneyMath128.saturatingAdd(12L, 30L));
        assertEquals(0L, MoneyMath128.utcEpochDay(0L));
        assertEquals(1L, MoneyMath128.utcEpochDay(86_400_000L));
        assertEquals(-1L, MoneyMath128.utcEpochDay(-1L));
    }
}
