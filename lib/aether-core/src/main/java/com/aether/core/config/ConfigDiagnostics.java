package com.aether.core.config;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Multi-issue configuration diagnostic accumulator capturing exact YAML key paths, 1-based
 * {@link SourceSpan} coordinates, and Levenshtein spelling suggestions without reflection.
 */
public final class ConfigDiagnostics {

    /** Severity level of a configuration diagnostic entry. */
    public enum Severity {
        ERROR,
        WARNING
    }

    /** Immutable structured diagnostic entry with optional source span and path. */
    public record Entry(
            Severity severity,
            @Nullable SourceSpan span,
            String path,
            String message
    ) {
        public Entry {
            Objects.requireNonNull(severity, "severity");
            Objects.requireNonNull(path, "path");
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
        private static final long serialVersionUID = 1L;
        private final transient List<Entry> entries;
        private final int suppressedCount;

        public ValidationException(String context, List<Entry> entries, int suppressedCount) {
            super(buildMessage(context, entries, suppressedCount));
            if (suppressedCount < 0) {
                throw new IllegalArgumentException("suppressedCount must be >= 0: " + suppressedCount);
            }
            this.entries = List.copyOf(entries);
            this.suppressedCount = suppressedCount;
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

    // One diagnostics instance belongs to a single decode traversal, including nested record codecs.
    boolean exactRecordKeys;
    private final int maxEntries;
    private final List<Entry> entries = new ArrayList<>();
    private int errorCount;
    private int warningCount;
    private int suppressedCount;

    public ConfigDiagnostics() { this(DEFAULT_MAX_ENTRIES); }
    public ConfigDiagnostics(int maxEntries) {
        if (maxEntries < 1) {
            throw new IllegalArgumentException("maxEntries must be >= 1: " + maxEntries);
        }
        this.maxEntries = maxEntries;
    }

    /** Speculative alternatives need separate errors but the same schema policy and limits. */
    ConfigDiagnostics fork() {
        var child = new ConfigDiagnostics(maxEntries);
        child.exactRecordKeys = exactRecordKeys;
        return child;
    }

    public void add(Severity severity, @Nullable SourceSpan span, String path, String message) {
        if (entries.size() < maxEntries) {
            Entry entry = new Entry(severity, span, path, message);
            recordSeverity(entry.severity());
            entries.add(entry);
            return;
        }
        Objects.requireNonNull(severity, "severity");
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(message, "message");
        recordSeverity(severity);
        suppressedCount++;
    }

    void addEntry(Entry entry) {
        recordSeverity(entry.severity());
        if (entries.size() < maxEntries) {
            entries.add(entry);
        } else {
            suppressedCount++;
        }
    }

    private void recordSeverity(Severity severity) {
        if (severity == Severity.ERROR) {
            errorCount++;
        } else {
            warningCount++;
        }
    }

    public void error(@Nullable SourceSpan span, String path, String message) { add(Severity.ERROR, span, path, message); }
    public void warn(@Nullable SourceSpan span, String path, String message) { add(Severity.WARNING, span, path, message); }

    public void error(YamlSection section, String relativePath, String message) {
        Objects.requireNonNull(section, "section");
        String full = section.fullPath(relativePath);
        add(Severity.ERROR, section.spanForFullPath(full), full, message);
    }

    public void warn(YamlSection section, String relativePath, String message) {
        Objects.requireNonNull(section, "section");
        String full = section.fullPath(relativePath);
        add(Severity.WARNING, section.spanForFullPath(full), full, message);
    }

    public void error(YamlNode.Mapping mapping, String relativePath, String message) {
        error(Objects.requireNonNull(mapping, "mapping").section(), relativePath, message);
    }

    public void warn(YamlNode.Mapping mapping, String relativePath, String message) {
        warn(Objects.requireNonNull(mapping, "mapping").section(), relativePath, message);
    }

    /** Emits warnings (with typo suggestions) for any direct key in {@code section} not matching {@code allowedKeys} adaptively. */
    public int warnUnknownKeys(YamlSection section, Set<String> allowedKeys) {
        Objects.requireNonNull(section, "section");
        Objects.requireNonNull(allowedKeys, "allowedKeys");
        return YamlKeyOps.warnUnknownKeys(section, allowedKeys, this);
    }

    /** Emits warnings (with typo suggestions) for any direct key in {@code mapping} not matching {@code allowedKeys} adaptively. */
    public int warnUnknownKeys(YamlNode.Mapping mapping, Set<String> allowedKeys) {
        return warnUnknownKeys(Objects.requireNonNull(mapping, "mapping").section(), allowedKeys);
    }

    public void merge(ConfigDiagnostics other) {
        Objects.requireNonNull(other, "other");
        for (int i = 0, n = other.entries.size(); i < n; i++) {
            addEntry(other.entries.get(i));
        }
        int extraErrors = other.errorCount - other.countInEntries(Severity.ERROR);
        int extraWarnings = other.warningCount - other.countInEntries(Severity.WARNING);
        errorCount += extraErrors;
        warningCount += extraWarnings;
        suppressedCount += other.suppressedCount;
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
