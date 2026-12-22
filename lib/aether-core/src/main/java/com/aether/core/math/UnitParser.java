package com.aether.core.math;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single-pass human-duration parser and formula sugar normalizer converting composite durations
 * ({@code 1d2h3m4s500ms}, {@code 80t}, {@code 4s}, {@code 1.5m}) and expression shorthands
 * ({@code 15%}, {@code 6~9}, kebab-case identifiers) into canonical {@link FormulaEngine} form.
 */
@ThreadSafe
public final class UnitParser {

    private static final Pattern INLINE_RANGE = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*~\\s*(\\d+(?:\\.\\d+)?)");
    private static final Pattern INLINE_PERCENT = Pattern.compile("(?<![\\w.])(\\d+(?:\\.\\d+)?)%");
    private static final Pattern INLINE_TIME = Pattern.compile("(?<![\\w.])(\\d+(?:\\.\\d+)?)(ms|t|s|m|h|d)(?![\\w.])");
    private static final Pattern KEBAB_IDENT = Pattern.compile("(?<![\\w.])([a-zA-Z_][a-zA-Z0-9_]*(?:-[a-zA-Z_][a-zA-Z0-9_]*)+)(?![\\w.])");
    private static final Pattern IDENT_PATTERN = Pattern.compile("\\b([a-zA-Z_][a-zA-Z0-9_]*)\\b");
    private static final Object2LongMap<String> UNIT_TO_MILLIS = buildUnitTable();

    private static Object2LongMap<String> buildUnitTable() {
        Object2LongOpenHashMap<String> map = new Object2LongOpenHashMap<>(16);
        map.defaultReturnValue(-1L);
        map.put("ms", 1L);
        map.put("t", 50L);
        map.put("tick", 50L);
        map.put("ticks", 50L);
        map.put("s", 1_000L);
        map.put("sec", 1_000L);
        map.put("m", 60_000L);
        map.put("min", 60_000L);
        map.put("h", 3_600_000L);
        map.put("d", 86_400_000L);
        return Object2LongMaps.unmodifiable(map);
    }

    private UnitParser() {}

    /**
     * Parses composite human duration expressions (e.g. {@code "1d2h3m4s500ms"}, {@code "20t"},
     * {@code "30s"}, {@code "1.5m"}) in a single character scan. Plain numbers default to seconds.
     */
    public static Duration parseDuration(String raw) {
        Objects.requireNonNull(raw, "raw");
        long millis = scanDurationMillis(raw, 1_000L, false, true);
        return Duration.ofMillis(millis);
    }

    /**
     * Parses a duration scalar or composite expression into server ticks (20 ticks/s).
     * Plain numbers without suffix are interpreted as ticks unless {@code defaultSeconds} is {@code true}.
     */
    public static long parseTicks(@Nullable Object raw, long fallback, boolean defaultSeconds) {
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            return Math.max(0L, Math.round(defaultSeconds ? v * 20.0D : v));
        }
        String text = raw.toString().trim();
        if (text.isEmpty()) {
            return fallback;
        }
        long millis = scanDurationMillis(text, defaultSeconds ? 1_000L : 50L, true, true);
        return Math.max(0L, Math.round(millis / 50.0D));
    }

    /** Parses a duration scalar or composite expression into milliseconds; plain numbers default to milliseconds. */
    public static long parseMillis(@Nullable Object raw, long fallback) {
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof Number n) {
            return Math.max(0L, Math.round(n.doubleValue()));
        }
        String text = raw.toString().trim();
        if (text.isEmpty()) {
            return fallback;
        }
        return Math.max(0L, scanDurationMillis(text, 1L, true, true));
    }

    /** Attempts to parse a duration into ticks without throwing, returning {@code -1L} on non-duration input. */
    public static long tryParseTicks(String text, boolean defaultSeconds) {
        long millis = scanDurationMillis(text, defaultSeconds ? 1_000L : 50L, true, false);
        return millis < 0L ? -1L : Math.max(0L, Math.round(millis / 50.0D));
    }

    /** Attempts to parse a duration into milliseconds without throwing, returning {@code -1L} on non-duration input. */
    public static long tryParseMillis(String text) {
        return scanDurationMillis(text, 1L, true, false);
    }

    /** Converts a numeric value with unit token into server ticks. */
    public static double toTicksDouble(double num, String unit) {
        long factorMs = UNIT_TO_MILLIS.getLong(unit.toLowerCase(Locale.ROOT));
        return factorMs > 0L ? num * (factorMs / 50.0D) : num;
    }

    public static boolean looksLikePercentage(@Nullable String raw) {
        return raw != null && raw.indexOf('%') >= 0 && INLINE_PERCENT.matcher(raw).find();
    }

    public static boolean looksLikeTime(@Nullable String raw) {
        return raw != null && INLINE_TIME.matcher(raw).find();
    }

    public static String normalizeVarName(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
    }

    /** Rewrites expression sugar ({@code a~b}, {@code 15%}, inline time units, kebab-case) into canonical form. */
    public static String normalizeFormula(@Nullable String raw, boolean convertTimeToTicks) {
        return normalizeFormula(raw, convertTimeToTicks, null);
    }

    /** Rewrites domain sugar via {@code preRewriter} followed by standard unit and identifier normalization. */
    public static String normalizeFormula(
            @Nullable String raw, boolean convertTimeToTicks, @Nullable UnaryOperator<String> preRewriter
    ) {
        if (raw == null || raw.isBlank()) {
            return "0";
        }
        String out = preRewriter != null ? preRewriter.apply(raw.trim()) : raw.trim();
        if (out.indexOf('~') >= 0) {
            out = INLINE_RANGE.matcher(out).replaceAll("rand($1, $2)");
        }
        if (out.indexOf('%') >= 0) {
            out = replacePercentages(out);
        }
        if (convertTimeToTicks) {
            out = replaceDurations(out);
        }
        if (out.indexOf('-') >= 0) {
            out = replaceKebabIdentifiers(out);
        }
        return out;
    }

    /** Rewrites matched DSL calls (capture group 1 = key) into synthetic variable names {@code prefix + key}. */
    public static String rewriteNamedCall(String input, Pattern pattern, String prefix) {
        if (input.indexOf('(') < 0) {
            return input;
        }
        Matcher m = pattern.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder sb = new StringBuilder(input.length() + 16);
        do {
            String key = m.group(1).toLowerCase(Locale.ROOT).replace('-', '_').replace('.', '_');
            m.appendReplacement(sb, Matcher.quoteReplacement(prefix + key));
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }

    /** Recursively inlines named dynamic sub-expressions with cycle protection up to depth 8. */
    public static String inlineDynamicVars(String expr, Map<String, String> dynamicVars) {
        if (dynamicVars == null || dynamicVars.isEmpty()) {
            return expr;
        }
        return inlineRecursive(expr, dynamicVars, new HashSet<>(), 0);
    }

    private static String inlineRecursive(String expr, Map<String, String> dynamicVars, Set<String> active, int depth) {
        if (depth >= 8) {
            return expr;
        }
        Matcher m = IDENT_PATTERN.matcher(expr);
        if (!m.find()) {
            return expr;
        }
        StringBuilder sb = null;
        do {
            String ident = m.group(1);
            String target = dynamicVars.get(ident);
            if (target != null && active.add(ident)) {
                if (sb == null) {
                    sb = new StringBuilder(expr.length() + 32);
                }
                String expanded = inlineRecursive(target, dynamicVars, active, depth + 1);
                active.remove(ident);
                m.appendReplacement(sb, Matcher.quoteReplacement("(" + expanded + ")"));
            } else if (sb != null) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            }
        } while (m.find());
        if (sb == null) {
            return expr;
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static long scanDurationMillis(String raw, long bareUnitMillis, boolean allowSign, boolean failOnInvalid) {
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return invalidOrFail(failOnInvalid, "Duration string cannot be blank");
        }
        int len = trimmed.length();
        int i = 0;
        boolean negative = false;
        if (allowSign && (trimmed.charAt(0) == '+' || trimmed.charAt(0) == '-')) {
            negative = trimmed.charAt(0) == '-';
            i = 1;
        }
        long total = scanSegments(trimmed, i, len, bareUnitMillis, failOnInvalid);
        if (total < 0L) {
            return -1L;
        }
        return negative ? 0L : total;
    }

    private static long scanSegments(String s, int start, int len, long bareUnitMillis, boolean failOnInvalid) {
        long total = 0L;
        int i = start;
        int segments = 0;
        while (i < len) {
            while (i < len && s.charAt(i) == ' ') {
                i++;
            }
            if (i >= len) {
                break;
            }
            int numEnd = scanNumberToken(s, i, len);
            if (numEnd <= i) {
                return invalidOrFail(failOnInvalid, "Invalid duration token near index " + i + ": " + s);
            }
            int unitStart = numEnd;
            int unitEnd = scanLetters(s, unitStart, len);
            long unitMs = resolveUnitMillis(s.substring(unitStart, unitEnd), bareUnitMillis);
            if (unitMs < 0L) {
                return invalidOrFail(failOnInvalid, "Unknown duration unit '" + s.substring(unitStart, unitEnd) + "' in: " + s);
            }
            long segMs = scaleSegmentMillis(s.substring(i, numEnd), unitMs, failOnInvalid);
            if (segMs < 0L) {
                return -1L;
            }
            total = safeAddMillis(total, segMs, failOnInvalid);
            if (total < 0L) {
                return -1L;
            }
            segments++;
            i = unitEnd;
        }
        return segments > 0 ? total : invalidOrFail(failOnInvalid, "Duration string cannot be blank");
    }

    private static int scanNumberToken(String s, int start, int len) {
        int i = start;
        boolean dot = false;
        int digits = 0;
        while (i < len) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                digits++;
                i++;
            } else if (c == '.' && !dot) {
                dot = true;
                i++;
            } else {
                break;
            }
        }
        return digits > 0 ? i : start;
    }

    private static int scanLetters(String s, int start, int len) {
        int i = start;
        while (i < len && Character.isLetter(s.charAt(i))) {
            i++;
        }
        return i;
    }

    private static long resolveUnitMillis(String rawUnit, long bareUnitMillis) {
        if (rawUnit.isEmpty()) {
            return bareUnitMillis;
        }
        return UNIT_TO_MILLIS.getLong(rawUnit.toLowerCase(Locale.ROOT));
    }

    private static long scaleSegmentMillis(String numText, long unitMs, boolean failOnInvalid) {
        if (numText.indexOf('.') >= 0) {
            double val = Double.parseDouble(numText) * unitMs;
            if (!Double.isFinite(val) || val > Long.MAX_VALUE) {
                return invalidOrFail(failOnInvalid, "Duration overflow: " + numText);
            }
            return Math.round(val);
        }
        try {
            return Math.multiplyExact(Long.parseLong(numText), unitMs);
        } catch (ArithmeticException | NumberFormatException ex) {
            return invalidOrFail(failOnInvalid, "Duration overflow: " + numText);
        }
    }

    private static long safeAddMillis(long a, long b, boolean failOnInvalid) {
        try {
            return Math.addExact(a, b);
        } catch (ArithmeticException ex) {
            return invalidOrFail(failOnInvalid, "Duration overflow");
        }
    }

    private static long invalidOrFail(boolean failOnInvalid, String message) {
        if (failOnInvalid) {
            throw new IllegalArgumentException(message);
        }
        return -1L;
    }

    private static String replacePercentages(String input) {
        return rewriteMatches(input, INLINE_PERCENT, m -> Double.toString(Double.parseDouble(m.group(1)) / 100.0D));
    }

    private static String replaceDurations(String input) {
        return rewriteMatches(input, INLINE_TIME, m -> Double.toString(toTicksDouble(Double.parseDouble(m.group(1)), m.group(2))));
    }

    private static String replaceKebabIdentifiers(String input) {
        return rewriteMatches(input, KEBAB_IDENT, m -> m.group(1).replace('-', '_'));
    }

    private static String rewriteMatches(String input, Pattern pattern, java.util.function.Function<Matcher, String> fn) {
        Matcher m = pattern.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuilder buf = new StringBuilder(input.length() + 8);
        do {
            m.appendReplacement(buf, Matcher.quoteReplacement(fn.apply(m)));
        } while (m.find());
        m.appendTail(buf);
        return buf.toString();
    }
}
