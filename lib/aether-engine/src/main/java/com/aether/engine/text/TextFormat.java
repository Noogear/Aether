package com.aether.engine.text;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;

import java.time.Duration;
import java.util.Objects;

/**
 * Zero-{@code BigDecimal}, zero-regex high-throughput number, duration, and progress-bar formatting
 * utilities for HUDs, menus, chat messages, and PlaceholderAPI expansions.
 */
public final class TextFormat {

    public enum CompactStyle { WESTERN, CJK }
    public enum DurationStyle { SHORT, COLON }

    private static final String[] WESTERN_SUFFIXES = {"", "K", "M", "B", "T", "Qa", "Qi"};
    private static final String[] CJK_SUFFIXES = {"", "万", "亿", "兆", "京"};
    private static final double[] POW10 = {1.0D, 10.0D, 100.0D, 1_000.0D, 10_000.0D};

    private TextFormat() {}

    /** Formats a long with compact human suffixes ({@code K/M/B/T/Qa/Qi} or {@code 万/亿/兆/京}). */
    public static String formatCompact(long value, CompactStyle style, int decimals) {
        return formatCompact((double) value, style, decimals);
    }

    /** Formats a double with compact suffixes using pure primitive arithmetic (zero {@code BigDecimal}). */
    public static String formatCompact(double value, CompactStyle style, int decimals) {
        Objects.requireNonNull(style, "style");
        if (!Double.isFinite(value)) return "0";
        int clampedDec = Math.max(0, Math.min(4, decimals));
        boolean negative = value < 0.0D;
        double abs = negative ? -value : value;
        double step = style == CompactStyle.WESTERN ? 1_000.0D : 10_000.0D;
        String[] suffixes = style == CompactStyle.WESTERN ? WESTERN_SUFFIXES : CJK_SUFFIXES;
        int unit = 0;
        while (abs >= step && unit + 1 < suffixes.length) {
            abs /= step;
            unit++;
        }
        String formatted = unit == 0 && abs == Math.rint(abs) && abs < 1e15
                ? Long.toString((long) abs)
                : formatFixedTrimmed(abs, clampedDec);
        String prefix = negative && !"0".equals(formatted) ? "-" : "";
        return prefix + formatted + suffixes[unit];
    }

    /** Formats an integer with ASCII comma thousands separators using a single stack-sized char buffer. */
    public static String formatGrouped(long value) {
        if (value > -1_000L && value < 1_000L) return Long.toString(value);
        String raw = Long.toString(value);
        boolean neg = value < 0L;
        int start = neg ? 1 : 0;
        int digits = raw.length() - start;
        int commas = (digits - 1) / 3;
        char[] out = new char[raw.length() + commas];
        int w = out.length - 1;
        int group = 0;
        for (int i = raw.length() - 1; i >= start; i--) {
            if (group == 3) {
                out[w--] = ',';
                group = 0;
            }
            out[w--] = raw.charAt(i);
            group++;
        }
        if (neg) out[0] = '-';
        return new String(out);
    }

    /** Formats a floating-point value with comma thousands grouping and trimmed fractional digits. */
    public static String formatGrouped(double value, int decimals) {
        if (!Double.isFinite(value)) return "0";
        int clampedDec = Math.max(0, Math.min(4, decimals));
        double scale = POW10[clampedDec];
        double rounded = Math.rint(value * scale) / scale;
        if (Math.abs(rounded) >= 9.0e18D) return Double.toString(value);
        boolean neg = rounded < 0.0D;
        double abs = neg ? -rounded : rounded;
        long whole = (long) abs;
        long frac = clampedDec == 0 ? 0L : Math.round((abs - whole) * scale);
        if (frac >= (long) scale && clampedDec > 0) {
            whole++;
            frac = 0L;
        }
        StringBuilder sb = new StringBuilder(24);
        if (neg && (whole != 0L || frac != 0L)) sb.append('-');
        sb.append(formatGrouped(whole));
        appendTrimmedFraction(sb, frac, clampedDec);
        return sb.toString();
    }

    /** Formats a {@link Duration} in {@link DurationStyle#SHORT} or {@link DurationStyle#COLON} form. */
    public static String formatDuration(Duration duration, DurationStyle style) {
        Objects.requireNonNull(duration, "duration");
        return formatDurationMillis(duration.toMillis(), style);
    }

    /** Formats milliseconds into compact human duration ({@code 1d 2h 3m 4s} or {@code 01:02:03}). */
    public static String formatDurationMillis(long millis, DurationStyle style) {
        Objects.requireNonNull(style, "style");
        long clamped = Math.max(0L, millis);
        if (style == DurationStyle.COLON) {
            long totalSec = clamped / 1_000L;
            long hours = totalSec / 3_600L;
            long minutes = (totalSec % 3_600L) / 60L;
            long seconds = totalSec % 60L;
            StringBuilder sb = new StringBuilder(10);
            if (hours > 0L) {
                appendTwoDigit(sb, hours);
                sb.append(':');
            }
            appendTwoDigit(sb, minutes);
            sb.append(':');
            appendTwoDigit(sb, seconds);
            return sb.toString();
        }
        if (clamped < 1_000L) return clamped + "ms";
        return formatShortDuration(clamped / 1_000L);
    }

    /**
     * Parses composite human duration expressions (e.g. {@code "1d2h3m4s500ms"}, {@code "20t"}, {@code "30s"})
     * in a single zero-regex scan. Supported units: {@code d}, {@code h}, {@code m}, {@code s}, {@code ms}, {@code t} (50ms).
     */
    public static Duration parseDuration(String raw) {
        Objects.requireNonNull(raw, "raw");
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) throw new IllegalArgumentException("Duration string cannot be blank");
        long totalMillis = 0L;
        int i = 0, len = trimmed.length();
        while (i < len) {
            while (i < len && trimmed.charAt(i) == ' ') i++;
            if (i >= len) break;
            int numStart = i;
            while (i < len && Character.isDigit(trimmed.charAt(i))) i++;
            if (i == numStart) throw new IllegalArgumentException("Invalid duration token near index " + i + ": " + raw);
            long amount = Long.parseLong(trimmed, numStart, i, 10);
            int unitStart = i;
            while (i < len && Character.isLetter(trimmed.charAt(i))) i++;
            String unit = trimmed.substring(unitStart, i).toLowerCase(java.util.Locale.ROOT);
            totalMillis = Math.addExact(totalMillis, Math.multiplyExact(amount, unitToMillis(unit, raw)));
        }
        return Duration.ofMillis(totalMillis);
    }

    /**
     * Builds a compact 2-segment Adventure {@link Component} progress bar (avoids allocating one
     * {@link Component} per glyph).
     */
    public static Component progressBar(
            double ratio,
            int length,
            char filledChar,
            char emptyChar,
            TextColor filledColor,
            TextColor emptyColor
    ) {
        Objects.requireNonNull(filledColor, "filledColor");
        Objects.requireNonNull(emptyColor, "emptyColor");
        if (length < 1) throw new IllegalArgumentException("Progress bar length must be >= 1: " + length);
        double clamped = Double.isFinite(ratio) ? Math.max(0.0D, Math.min(1.0D, ratio)) : 0.0D;
        int filled = (int) Math.round(clamped * length);
        int empty = length - filled;
        if (empty == 0) return Component.text(repeatChar(filledChar, filled), filledColor);
        if (filled == 0) return Component.text(repeatChar(emptyChar, empty), emptyColor);
        return Component.text()
                .append(Component.text(repeatChar(filledChar, filled), filledColor))
                .append(Component.text(repeatChar(emptyChar, empty), emptyColor))
                .build();
    }

    /** Returns the shared safe-user {@link MiniMessage} whitelist (colors, gradients, basic styles only). */
    public static MiniMessage safeUserMiniMessage() {
        return SafeMiniMessage.forProfile(SafeMiniMessage.SafeProfile.SAFE_USER);
    }

    private static String formatFixedTrimmed(double abs, int decimals) {
        if (decimals == 0) return Long.toString(Math.round(abs));
        double scale = POW10[decimals];
        long scaled = Math.round(abs * scale);
        long div = (long) scale;
        long whole = scaled / div;
        long frac = scaled % div;
        StringBuilder sb = new StringBuilder(16);
        sb.append(whole);
        appendTrimmedFraction(sb, frac, decimals);
        return sb.toString();
    }

    private static void appendTrimmedFraction(StringBuilder sb, long frac, int decimals) {
        if (decimals <= 0 || frac <= 0L) return;
        char[] digits = new char[decimals];
        long rem = frac;
        for (int i = decimals - 1; i >= 0; i--) {
            digits[i] = (char) ('0' + (rem % 10L));
            rem /= 10L;
        }
        int end = decimals;
        while (end > 0 && digits[end - 1] == '0') end--;
        if (end > 0) {
            sb.append('.');
            sb.append(digits, 0, end);
        }
    }

    private static String formatShortDuration(long totalSeconds) {
        long days = totalSeconds / 86_400L;
        long hours = (totalSeconds % 86_400L) / 3_600L;
        long minutes = (totalSeconds % 3_600L) / 60L;
        long seconds = totalSeconds % 60L;
        StringBuilder sb = new StringBuilder(16);
        appendUnit(sb, days, 'd');
        appendUnit(sb, hours, 'h');
        appendUnit(sb, minutes, 'm');
        if (seconds > 0L || sb.isEmpty()) appendUnit(sb, seconds, 's');
        return sb.toString();
    }

    private static void appendUnit(StringBuilder sb, long val, char unit) {
        if (val <= 0L && (!sb.isEmpty() || unit != 's')) return;
        if (!sb.isEmpty()) sb.append(' ');
        sb.append(val).append(unit);
    }

    private static void appendTwoDigit(StringBuilder sb, long val) {
        if (val < 10L) sb.append('0');
        sb.append(val);
    }

    private static long unitToMillis(String unit, String raw) {
        if (unit.isEmpty() || "s".equals(unit)) return 1_000L;
        return switch (unit) {
            case "d" -> 86_400_000L;
            case "h" -> 3_600_000L;
            case "m" -> 60_000L;
            case "ms" -> 1L;
            case "t" -> 50L;
            default -> throw new IllegalArgumentException("Unknown duration unit '" + unit + "' in: " + raw);
        };
    }

    private static String repeatChar(char c, int count) {
        char[] buf = new char[count];
        java.util.Arrays.fill(buf, c);
        return new String(buf);
    }
}
