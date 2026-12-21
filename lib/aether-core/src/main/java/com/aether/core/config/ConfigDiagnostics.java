package com.aether.core.config;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Multi-issue configuration diagnostic accumulator capturing exact YAML key paths, 1-based
 * {@link SourceSpan} coordinates, and Levenshtein spelling suggestions without reflection.
 */
public final class ConfigDiagnostics {

    public enum Severity {
        ERROR,
        WARNING
    }

    public record Entry(
            Severity severity,
            @Nullable SourceSpan span,
            String path,
            String message
    ) {
        public Entry {
            Objects.requireNonNull(severity, "severity");
            path = path == null ? "" : path;
            Objects.requireNonNull(message, "message");
        }

        public String format() {
            StringBuilder sb = new StringBuilder().append('[').append(severity).append("] ");
            if (span != null) sb.append(span.format()).append(' ');
            if (!path.isEmpty()) sb.append('(').append(path).append("): ");
            return sb.append(message).toString();
        }
    }

    public static final int DEFAULT_MAX_ENTRIES = 256;

    /** Structured exception raised when one or more configuration {@link Severity#ERROR} entries exist. */
    public static final class ValidationException extends IllegalArgumentException {
        private final List<Entry> entries;
        private final int suppressedCount;

        public ValidationException(String context, List<Entry> entries) { this(context, entries, 0); }

        public ValidationException(String context, List<Entry> entries, int suppressedCount) {
            super(buildMessage(context, entries, suppressedCount));
            this.entries = List.copyOf(entries);
            this.suppressedCount = Math.max(0, suppressedCount);
        }

        public List<Entry> entries() { return entries; }
        public int suppressedCount() { return suppressedCount; }

        private static String buildMessage(String context, List<Entry> entries, int suppressedCount) {
            StringBuilder sb = new StringBuilder("Configuration validation failed for '").append(context).append("':");
            for (int i = 0, n = entries.size(); i < n; i++) sb.append('\n').append("  ").append(entries.get(i).format());
            if (suppressedCount > 0) sb.append("\n  ... and ").append(suppressedCount).append(" more issue(s) suppressed");
            return sb.toString();
        }
    }

    private final int maxEntries;
    private final List<Entry> entries = new ArrayList<>();
    private int errorCount;
    private int warningCount;
    private int suppressedCount;

    public ConfigDiagnostics() { this(DEFAULT_MAX_ENTRIES); }
    public ConfigDiagnostics(int maxEntries) { this.maxEntries = Math.max(1, maxEntries); }

    public void add(Severity severity, @Nullable SourceSpan span, String path, String message) {
        if (severity == Severity.ERROR) errorCount++; else warningCount++;
        if (entries.size() < maxEntries) entries.add(new Entry(severity, span, path, message));
        else suppressedCount++;
    }

    public void error(@Nullable SourceSpan span, String path, String message) { add(Severity.ERROR, span, path, message); }
    public void warn(@Nullable SourceSpan span, String path, String message) { add(Severity.WARNING, span, path, message); }

    public void error(YamlSection section, String relativePath, String message) {
        Objects.requireNonNull(section, "section");
        add(Severity.ERROR, section.spanOf(relativePath), section.fullPath(relativePath), message);
    }

    public void warn(YamlSection section, String relativePath, String message) {
        Objects.requireNonNull(section, "section");
        add(Severity.WARNING, section.spanOf(relativePath), section.fullPath(relativePath), message);
    }

    /** Validates a required non-blank string, recording an error and returning {@code ""} if absent. */
    public String requireString(YamlSection section, String path) {
        String val = section.string(path, "");
        if (val.isBlank()) {
            error(section, path, "Missing required non-blank string");
            return "";
        }
        return val;
    }

    /** Validates an integer within {@code [min, max]}, recording an error and returning {@code defaultValue} on failure. */
    public int requireIntInRange(YamlSection section, String path, int min, int max, int defaultValue) {
        if (!section.contains(path)) return defaultValue;
        try {
            int val = section.intValue(path, defaultValue);
            if (val < min || val > max) {
                error(section, path, "Expected integer in [" + min + ", " + max + "], got " + val);
                return defaultValue;
            }
            return val;
        } catch (NumberFormatException ex) {
            error(section, path, "Invalid integer value: '" + section.string(path, "") + "'");
            return defaultValue;
        }
    }

    /** Validates a long within {@code [min, max]}, recording an error and returning {@code defaultValue} on failure. */
    public long requireLongInRange(YamlSection section, String path, long min, long max, long defaultValue) {
        if (!section.contains(path)) return defaultValue;
        try {
            long val = section.longValue(path, defaultValue);
            if (val < min || val > max) {
                error(section, path, "Expected long in [" + min + ", " + max + "], got " + val);
                return defaultValue;
            }
            return val;
        } catch (NumberFormatException ex) {
            error(section, path, "Invalid long value: '" + section.string(path, "") + "'");
            return defaultValue;
        }
    }

    /** Validates a finite double within {@code [min, max]}, recording an error on failure. */
    public double requireDoubleInRange(YamlSection section, String path, double min, double max, double defaultValue) {
        if (!section.contains(path)) return defaultValue;
        try {
            double val = section.doubleValue(path, defaultValue);
            if (!Double.isFinite(val) || val < min || val > max) {
                error(section, path, "Expected finite number in [" + min + ", " + max + "], got " + val);
                return defaultValue;
            }
            return val;
        } catch (NumberFormatException ex) {
            error(section, path, "Invalid decimal value: '" + section.string(path, "") + "'");
            return defaultValue;
        }
    }

    /** Parses an enum constant case-insensitively (accepting '-' for '_'), suggesting close matches on typo. */
    public <E extends Enum<E>> E requireEnum(YamlSection section, String path, Class<E> enumType, E defaultValue) {
        Objects.requireNonNull(enumType, "enumType");
        if (!section.contains(path)) return defaultValue;
        String raw = section.string(path, "").strip();
        String normalized = raw.toUpperCase(Locale.ROOT).replace('-', '_');
        List<String> names = new ArrayList<>();
        for (E constant : EnumSet.allOf(enumType)) {
            if (constant.name().equals(normalized)) return constant;
            names.add(constant.name());
        }
        String hint = closestMatch(normalized, names);
        String msg = "Unknown value '" + raw + "' (allowed: " + String.join(", ", names) + ")"
                + (hint != null ? ". Did you mean '" + hint + "'?" : "");
        error(section, path, msg);
        return defaultValue;
    }

    /** Emits warnings (with typo suggestions) for any direct key in {@code section} not in {@code allowedKeys}. */
    public int warnUnknownKeys(YamlSection section, Set<String> allowedKeys) {
        Objects.requireNonNull(section, "section");
        Objects.requireNonNull(allowedKeys, "allowedKeys");
        int unknown = 0;
        for (String key : section.keys()) {
            if (allowedKeys.contains(key)) continue;
            unknown++;
            String hint = closestMatch(key, allowedKeys);
            String msg = hint != null
                    ? "Unknown key '" + key + "'. Did you mean '" + hint + "'?"
                    : "Unknown key '" + key + "'";
            warn(section, key, msg);
        }
        return unknown;
    }

    public void merge(ConfigDiagnostics other) {
        Objects.requireNonNull(other, "other");
        for (int i = 0, n = other.entries.size(); i < n; i++) {
            Entry e = other.entries.get(i);
            add(e.severity(), e.span(), e.path(), e.message());
        }
        int extraErrors = other.errorCount - other.countInEntries(Severity.ERROR);
        int extraWarnings = other.warningCount - other.countInEntries(Severity.WARNING);
        errorCount += Math.max(0, extraErrors);
        warningCount += Math.max(0, extraWarnings);
        suppressedCount += Math.max(0, other.suppressedCount);
    }

    public boolean hasErrors() { return errorCount > 0; }
    public boolean hasWarnings() { return warningCount > 0; }
    public boolean isEmpty() { return errorCount == 0 && warningCount == 0; }
    public int errorCount() { return errorCount; }
    public int warningCount() { return warningCount; }
    public int suppressedCount() { return suppressedCount; }
    public List<Entry> entries() { return List.copyOf(entries); }

    public List<Entry> errors() { return filterBy(Severity.ERROR); }
    public List<Entry> warnings() { return filterBy(Severity.WARNING); }

    public String formatReport() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0, n = entries.size(); i < n; i++) {
            if (i > 0) sb.append('\n');
            sb.append(entries.get(i).format());
        }
        if (suppressedCount > 0) {
            if (!sb.isEmpty()) sb.append('\n');
            sb.append("... and ").append(suppressedCount).append(" more issue(s) suppressed");
        }
        return sb.toString();
    }

    public void throwIfErrors(String context) {
        if (errorCount > 0) {
            throw new ValidationException(context, entries, suppressedCount);
        }
    }

    private int countInEntries(Severity severity) {
        int c = 0;
        for (int i = 0, n = entries.size(); i < n; i++) if (entries.get(i).severity() == severity) c++;
        return c;
    }

    /** Returns the closest candidate within bounded Levenshtein edit distance, or {@code null}. */
    public static @Nullable String closestMatch(String input, Collection<String> candidates) {
        if (input.isEmpty() || candidates.isEmpty()) return null;
        String lower = input.toLowerCase(Locale.ROOT);
        int maxDist = Math.max(1, Math.min(3, lower.length() / 3 + 1));
        String best = null;
        int bestDist = maxDist + 1;
        for (String cand : candidates) {
            int d = levenshtein(lower, cand.toLowerCase(Locale.ROOT));
            if (d < bestDist) {
                bestDist = d;
                best = cand;
            }
        }
        return best;
    }

    private List<Entry> filterBy(Severity severity) {
        List<Entry> out = new ArrayList<>();
        for (int i = 0, n = entries.size(); i < n; i++) {
            Entry e = entries.get(i);
            if (e.severity() == severity) out.add(e);
        }
        return List.copyOf(out);
    }

    private static int levenshtein(String a, String b) {
        int m = a.length(), n = b.length();
        int[] prev = new int[n + 1];
        int[] curr = new int[n + 1];
        for (int j = 0; j <= n; j++) prev[j] = j;
        for (int i = 1; i <= m; i++) {
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= n; j++) {
                int cost = ca == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[n];
    }
}
