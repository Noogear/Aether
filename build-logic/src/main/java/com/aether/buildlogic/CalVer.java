package com.aether.buildlogic;

import java.time.YearMonth;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Short-year, unpadded-month calendar version ({@code YY.M.N}, e.g. {@code 26.12.1} or {@code 27.4.2}).
 */
public record CalVer(int year, int month, int release) implements Comparable<CalVer> {

    private static final Pattern STRICT_PATTERN = Pattern.compile("^(\\d{2})\\.([1-9]|1[0-2])\\.([1-9]\\d*)$");

    public CalVer {
        if (year < 0 || year > 99) {
            throw new IllegalArgumentException("Short year must be in 0..99, got " + year);
        }
        if (month < 1 || month > 12) {
            throw new IllegalArgumentException("Month must be in 1..12, got " + month);
        }
        if (release < 1) {
            throw new IllegalArgumentException("Release counter must be >= 1, got " + release);
        }
    }

    /** Parses a strict {@code YY.M.N} version string without leading zeros in month or release. */
    public static Optional<CalVer> parse(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        Matcher matcher = STRICT_PATTERN.matcher(raw.trim());
        if (!matcher.matches()) {
            return Optional.empty();
        }
        try {
            int yy = Integer.parseInt(matcher.group(1));
            int mm = Integer.parseInt(matcher.group(2));
            int rel = Integer.parseInt(matcher.group(3));
            return Optional.of(new CalVer(yy, mm, rel));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    /** Parses a namespaced release tag {@code <prefix>/<YY.M.N>}. */
    public static Optional<CalVer> parseTag(String tagPrefix, String tagName) {
        if (tagPrefix == null || tagName == null) {
            return Optional.empty();
        }
        String expectedPrefix = tagPrefix + "/";
        if (!tagName.startsWith(expectedPrefix)) {
            return Optional.empty();
        }
        return parse(tagName.substring(expectedPrefix.length()));
    }

    /** Returns the first release version ({@code YY.M.1}) for {@code targetYm}. */
    public static CalVer initialFor(YearMonth targetYm) {
        return new CalVer(Math.floorMod(targetYm.getYear(), 100), targetYm.getMonthValue(), 1);
    }

    /**
     * Computes the next monotonically increasing release version for {@code targetYm}:
     * resets to {@code .1} on a newer month/year, otherwise increments the release counter.
     */
    public CalVer nextFor(YearMonth targetYm) {
        int targetYear = Math.floorMod(targetYm.getYear(), 100);
        int targetMonth = targetYm.getMonthValue();
        if (targetYear > this.year || (targetYear == this.year && targetMonth > this.month)) {
            return new CalVer(targetYear, targetMonth, 1);
        }
        return new CalVer(this.year, this.month, this.release + 1);
    }

    /** Formats the namespaced Git tag {@code <prefix>/<YY.M.N>}. */
    public String toTag(String tagPrefix) {
        return tagPrefix + "/" + this;
    }

    @Override
    public int compareTo(CalVer other) {
        int cmp = Integer.compare(this.year, other.year);
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(this.month, other.month);
        if (cmp != 0) {
            return cmp;
        }
        return Integer.compare(this.release, other.release);
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT, "%02d.%d.%d", year, month, release);
    }
}
