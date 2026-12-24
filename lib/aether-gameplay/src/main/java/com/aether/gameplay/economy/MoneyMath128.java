package com.aether.gameplay.economy;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ZeroAlloc;

import java.math.BigInteger;
import java.util.Objects;

/**
 * Exact fixed-point 128-bit integer math in minor currency units with zero {@code BigDecimal} allocation.
 */
@HotPath
public final class MoneyMath128 {

    public static final int PPM_ONE = 1_000_000;
    public static final int BPS_ONE = 10_000;
    private static final long[] POW10 = {
            1L, 10L, 100L, 1_000L, 10_000L, 100_000L,
            1_000_000L, 10_000_000L, 100_000_000L, 1_000_000_000L
    };

    /** Rounding mode applied during 128-bit fixed-point division and conversion. */
    public enum Rounding { FLOOR, CEIL, HALF_UP }

    private MoneyMath128() {}

    private static final long MILLIS_PER_DAY = 86_400_000L;

    @ZeroAlloc
    public static long pow10(int scale) {
        if (scale < 0 || scale >= POW10.length) {
            throw new IllegalArgumentException("Unsupported currency scale: " + scale);
        }
        return POW10[scale];
    }

    /** Branchless-style saturating signed {@code long} addition clamped to {@link Long#MIN_VALUE}/{@link Long#MAX_VALUE}. */
    @ZeroAlloc
    public static long saturatingAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0L) {
            return r < 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return r;
    }

    /** Computes the UTC epoch day for {@code epochMillis} without allocating {@code LocalDate}. */
    @ZeroAlloc
    public static long utcEpochDay(long epochMillis) {
        return Math.floorDiv(epochMillis, MILLIS_PER_DAY);
    }

    @ZeroAlloc
    public static long multiplyPpm(long amount, long ppm, Rounding rounding) {
        return multiplyDiv(amount, ppm, PPM_ONE, rounding);
    }

    @ZeroAlloc
    public static long multiplyBps(long amount, long bps, Rounding rounding) {
        return multiplyDiv(amount, bps, BPS_ONE, rounding);
    }

    /** Exact signed 128-bit {@code (a * b) / divisor} with explicit rounding and overflow checks. */
    @ZeroAlloc
    public static long multiplyDiv(long a, long b, long divisor, Rounding rounding) {
        Objects.requireNonNull(rounding, "rounding");
        if (divisor <= 0L) {
            throw new IllegalArgumentException("Divisor must be positive: " + divisor);
        }
        if (a == 0L || b == 0L) {
            return 0L;
        }
        long low = a * b;
        long high = Math.multiplyHigh(a, b);
        if (high == (low >> 63)) {
            return applyRounding(low / divisor, low % divisor, divisor, rounding);
        }
        return multiplyDivWide(a, b, divisor, rounding);
    }

    /** Safe finite double-to-minor conversion for external Vault bridges. */
    @ZeroAlloc
    public static long fromDouble(double value, int scale, Rounding rounding) {
        Objects.requireNonNull(rounding, "rounding");
        if (!Double.isFinite(value)) {
            throw new ArithmeticException("Non-finite monetary value: " + value);
        }
        double scaled = value * pow10(scale);
        if (!Double.isFinite(scaled)) {
            throw new ArithmeticException("Monetary value overflow: " + value);
        }
        double rounded = switch (rounding) {
            case FLOOR -> Math.floor(scaled);
            case CEIL -> Math.ceil(scaled);
            case HALF_UP -> roundHalfAwayFromZero(scaled);
        };
        if (rounded >= 9223372036854775808.0D || rounded < -9223372036854775808.0D) {
            throw new ArithmeticException("Monetary value exceeds long range: " + value);
        }
        return (long) rounded;
    }

    private static double roundHalfAwayFromZero(double value) {
        if (value >= 0.0D) {
            double floor = Math.floor(value);
            return (value - floor) >= 0.5D ? floor + 1.0D : floor;
        }
        double ceil = Math.ceil(value);
        return (ceil - value) >= 0.5D ? ceil - 1.0D : ceil;
    }

    /** Exact string-to-minor parser supporting optional k/m/b suffixes (e.g. "12.5", "1.5k", "2m"). */
    public static long parseMinor(String input, int scale) {
        Objects.requireNonNull(input, "input");
        String text = input.strip();
        if (text.isEmpty()) throw new IllegalArgumentException("Empty monetary amount");
        int suffixDigits = 0;
        char last = Character.toLowerCase(text.charAt(text.length() - 1));
        if (last == 'k' || last == 'm' || last == 'b') {
            suffixDigits = last == 'k' ? 3 : (last == 'm' ? 6 : 9);
            text = text.substring(0, text.length() - 1).strip();
        }
        if (text.isEmpty() || text.startsWith("-")) {
            throw new IllegalArgumentException("Amount must be positive: " + input);
        }
        return parseUnsignedDecimal(text, scale, suffixDigits);
    }

    /** Cold-path proportional split of {@code totalMinor} across non-negative {@code weights} using exact {@link BigInteger} cumulative rounding. */
    public static long[] splitProportional(long totalMinor, long[] weights) {
        Objects.requireNonNull(weights, "weights");
        if (totalMinor < 0L) throw new IllegalArgumentException("totalMinor must be >= 0: " + totalMinor);
        BigInteger totalWeight = BigInteger.ZERO;
        for (long w : weights) {
            if (w < 0L) throw new IllegalArgumentException("weight must be >= 0: " + w);
            if (w > 0L) totalWeight = totalWeight.add(BigInteger.valueOf(w));
        }
        if (totalWeight.signum() == 0) throw new IllegalArgumentException("Total weight must be > 0");
        long[] out = new long[weights.length];
        if (totalMinor == 0L) return out;
        BigInteger total = BigInteger.valueOf(totalMinor);
        BigInteger prefix = BigInteger.ZERO;
        long distributed = 0L;
        for (int i = 0; i < weights.length; i++) {
            if (weights[i] == 0L) continue;
            prefix = prefix.add(BigInteger.valueOf(weights[i]));
            long target = prefix.multiply(total).divide(totalWeight).longValueExact();
            out[i] = target - distributed;
            distributed = target;
        }
        return out;
    }

    /** Fixed-scale primitive string formatting without {@code BigDecimal} (e.g. 12345, scale 2 -> "123.45"). */
    public static String formatMinor(long minor, int scale) {
        if (scale == 0) {
            return Long.toString(minor);
        }
        long factor = pow10(scale);
        boolean negative = minor < 0L;
        long whole = Math.abs(minor / factor);
        long frac = Math.abs(minor % factor);
        char[] buf = new char[28];
        int pos = writeDigits(buf, buf.length, frac, scale);
        buf[--pos] = '.';
        pos = writeWholeDigits(buf, pos, whole);
        if (negative) {
            buf[--pos] = '-';
        }
        return new String(buf, pos, buf.length - pos);
    }

    private static long parseUnsignedDecimal(String text, int scale, int suffixDigits) {
        int dot = text.indexOf('.');
        String wholeStr = dot < 0 ? text : text.substring(0, dot);
        String fracStr = dot < 0 ? "" : text.substring(dot + 1);
        if ((wholeStr.isEmpty() && fracStr.isEmpty()) || !isAsciiDigits(wholeStr) || !isAsciiDigits(fracStr)) {
            throw new IllegalArgumentException("Invalid decimal format: " + text);
        }
        int totalShift = scale + suffixDigits;
        if (fracStr.length() > totalShift) {
            throw new IllegalArgumentException("Too many decimal places (max " + totalShift + "): ." + fracStr);
        }
        long whole = wholeStr.isEmpty() ? 0L : Long.parseLong(wholeStr);
        long baseMinor = Math.multiplyExact(Math.multiplyExact(whole, pow10(scale)), pow10(suffixDigits));
        if (!fracStr.isEmpty()) {
            long fracRaw = Long.parseLong(fracStr);
            int shift = totalShift - fracStr.length();
            long fracMinor = shift < POW10.length
                    ? Math.multiplyExact(fracRaw, POW10[shift])
                    : Math.multiplyExact(Math.multiplyExact(fracRaw, POW10[9]), pow10(shift - 9));
            baseMinor = Math.addExact(baseMinor, fracMinor);
        }
        return baseMinor;
    }

    private static boolean isAsciiDigits(String text) {
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    private static long multiplyDivWide(long a, long b, long divisor, Rounding rounding) {
        boolean negative = (a < 0L) ^ (b < 0L);
        long ua = a < 0L ? -a : a;
        long ub = b < 0L ? -b : b;
        long uLow = ua * ub;
        long uHigh = Math.unsignedMultiplyHigh(ua, ub);
        long uq = divideUnsigned128Quotient(uHigh, uLow, divisor);
        long ur = uLow - uq * divisor;
        if (!negative) {
            if (uq < 0L) throw new ArithmeticException("long overflow");
            return applyRounding(uq, ur, divisor, rounding);
        }
        if (Long.compareUnsigned(uq, Long.MIN_VALUE) > 0) {
            throw new ArithmeticException("long overflow");
        }
        return applyRounding(-uq, -ur, divisor, rounding);
    }

    private static long applyRounding(long quotient, long remainder, long divisor, Rounding rounding) {
        if (remainder == 0L) {
            return quotient;
        }
        return switch (rounding) {
            case FLOOR -> remainder < 0L ? Math.decrementExact(quotient) : quotient;
            case CEIL -> remainder > 0L ? Math.incrementExact(quotient) : quotient;
            case HALF_UP -> {
                long absRem = Math.abs(remainder);
                long half = divisor >>> 1;
                boolean roundUp = (divisor & 1L) == 0L ? absRem >= half : absRem > half;
                yield roundUp ? Math.addExact(quotient, Long.signum(remainder)) : quotient;
            }
        };
    }

    private static long divideUnsigned128Quotient(long uHigh, long uLow, long divisor) {
        if (Long.compareUnsigned(uHigh, divisor) >= 0) {
            throw new ArithmeticException("128-bit division overflow");
        }
        if (uHigh == 0L) {
            return Long.divideUnsigned(uLow, divisor);
        }
        int shift = Long.numberOfLeadingZeros(divisor);
        long vn = divisor << shift;
        long vn1 = vn >>> 32;
        long vn0 = vn & 0xFFFFFFFFL;
        long unHigh = shift == 0 ? uHigh : (uHigh << shift) | (uLow >>> (64 - shift));
        long unLow = uLow << shift;
        long q1 = refineDigit(unHigh, unLow >>> 32, vn1, vn0);
        long un21 = (unHigh << 32) + (unLow >>> 32) - q1 * vn;
        long q0 = refineDigit(un21, unLow & 0xFFFFFFFFL, vn1, vn0);
        return (q1 << 32) | q0;
    }

    private static long refineDigit(long dividendHigh, long nextWord, long vn1, long vn0) {
        long q = Long.divideUnsigned(dividendHigh, vn1);
        long rhat = dividendHigh - q * vn1;
        while (q >= 0x1_0000_0000L || Long.compareUnsigned(q * vn0, (rhat << 32) | nextWord) > 0) {
            q--;
            rhat += vn1;
            if (rhat >= 0x1_0000_0000L) break;
        }
        return q;
    }

    private static int writeDigits(char[] buf, int pos, long value, int count) {
        long v = value;
        for (int i = 0; i < count; i++) {
            buf[--pos] = (char) ('0' + (v % 10L));
            v /= 10L;
        }
        return pos;
    }

    private static int writeWholeDigits(char[] buf, int pos, long whole) {
        long w = whole;
        do {
            buf[--pos] = (char) ('0' + (w % 10L));
            w /= 10L;
        } while (w > 0L);
        return pos;
    }
}
