package com.aether.core.execution;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.registry.AssetKey;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Shared argument parsing and string utilities for {@link ActionParser} and internal UI verbs.
 */
public final class ActionArgParsers {

    private ActionArgParsers() {}

    static @Nullable ActionNode parseInc(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        int sp = indexOfWhitespace(arg, 0);
        if (sp <= 0) return err(diag, span, path, "inc expects '<key> <delta>[;<min>;<max>]'");
        String key = arg.substring(0, sp);
        List<String> parts = splitChar(arg.substring(sp + 1).strip(), ';');
        if (parts.isEmpty() || parts.size() > 3) return err(diag, span, path, "Invalid inc delta/bounds '" + arg + "'");
        String deltaRaw = parts.getFirst().strip();
        Double delta = ConditionExpr.parseFiniteDouble(deltaRaw);
        if (delta == null) return err(diag, span, path, "Invalid inc delta '" + deltaRaw + "'");
        Double min = parseOptionalBound(parts, 1, Double.NEGATIVE_INFINITY, "min", span, path, diag);
        Double max = parseOptionalBound(parts, 2, Double.POSITIVE_INFINITY, "max", span, path, diag);
        if (min == null || max == null) return null;
        if (min > max) return err(diag, span, path, "inc min bound exceeds max bound");
        boolean intStep = ConditionExpr.isStrictInteger(deltaRaw)
                && (!Double.isFinite(min) || min == Math.rint(min))
                && (!Double.isFinite(max) || max == Math.rint(max));
        return new ActionNode.IncVar(key, delta, intStep, min, max);
    }

    static @Nullable ActionNode parseTitle(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = splitChar(arg, ';');
        if (parts.isEmpty() || parts.size() > 5) {
            return err(diag, span, path, "title expects '<title>[;<subtitle>[;<in>;<stay>;<out>]]'");
        }
        Integer in = parseOptionalInt(parts, 2, ActionNode.DEFAULT_TITLE_FADE_IN, 0, ActionNode.MAX_TITLE_FADE, "fadeIn", span, path, diag);
        Integer stay = parseOptionalInt(parts, 3, ActionNode.DEFAULT_TITLE_STAY, 0, ActionNode.MAX_TITLE_STAY, "stay", span, path, diag);
        Integer out = parseOptionalInt(parts, 4, ActionNode.DEFAULT_TITLE_FADE_OUT, 0, ActionNode.MAX_TITLE_FADE, "fadeOut", span, path, diag);
        if (in == null || stay == null || out == null) return null;
        return new ActionNode.Title(
                CompiledText.compile(parts.getFirst()),
                CompiledText.compile(parts.size() >= 2 ? parts.get(1) : ""),
                in, stay, out
        );
    }

    static @Nullable ActionNode parseSound(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = splitWhitespace(arg);
        if (parts.isEmpty() || parts.size() > 3) {
            return err(diag, span, path, "sound expects '<key> [<vol> [<pitch>]]', got '" + arg + "'");
        }
        CompiledText keyExpr = CompiledText.compile(parts.getFirst());
        AssetKey staticKey = keyExpr.isStatic() ? parseSoundKeyOrNull(parts.getFirst()) : null;
        if (keyExpr.isStatic() && staticKey == null) {
            return err(diag, span, path, "Invalid sound key '" + parts.getFirst() + "'");
        }
        String volRaw = parts.size() >= 2 ? parts.get(1) : "1.0";
        String pitchRaw = parts.size() == 3 ? parts.get(2) : "1.0";
        CompiledText volExpr = CompiledText.compile(volRaw);
        CompiledText pitchExpr = CompiledText.compile(pitchRaw);
        float staticVol = parseStaticFloat(volExpr, volRaw, 0.0F, ActionNode.MAX_SOUND_VOLUME, "volume", span, path, diag);
        float staticPitch = parseStaticFloat(pitchExpr, pitchRaw, 0.0F, ActionNode.MAX_SOUND_PITCH, "pitch", span, path, diag);
        if (Float.isNaN(staticVol) || Float.isNaN(staticPitch)) return null;
        return new ActionNode.Sound(keyExpr, staticKey, volExpr, staticVol, pitchExpr, staticPitch);
    }

    public static @Nullable AssetKey parseSoundKeyOrNull(String raw) {
        return AssetKey.tryParse(Objects.requireNonNull(raw, "raw"), "minecraft");
    }

    public static List<String> splitChar(String s, char delim) {
        List<String> out = new ArrayList<>(4);
        int start = 0;
        for (int i = 0, len = s.length(); i < len; i++) {
            if (s.charAt(i) == delim) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }

    public static List<String> splitWhitespace(String s) {
        List<String> out = new ArrayList<>(4);
        int i = 0;
        int len = s.length();
        while (i < len) {
            while (i < len && Character.isWhitespace(s.charAt(i))) i++;
            if (i >= len) break;
            int start = i;
            while (i < len && !Character.isWhitespace(s.charAt(i))) i++;
            out.add(s.substring(start, i));
        }
        return out;
    }

    public static int indexOfWhitespace(String s, int from) {
        for (int i = from, n = s.length(); i < n; i++) {
            if (Character.isWhitespace(s.charAt(i))) return i;
        }
        return -1;
    }

    public static String sanitizeCmd(String raw) {
        String cleaned = raw.replace('\r', ' ').replace('\n', ' ').strip();
        return cleaned.startsWith("/") ? cleaned.substring(1).strip() : cleaned;
    }

    public static @Nullable Float tryParseFloat(String raw) {
        Double parsed = ConditionExpr.parseFiniteDouble(raw.strip());
        return parsed != null ? parsed.floatValue() : null;
    }

    public static float parseFloat(String raw, float fallback) {
        Double parsed = ConditionExpr.parseFiniteDouble(raw.strip());
        return parsed != null ? parsed.floatValue() : fallback;
    }

    public static @Nullable Integer parseIntInRange(
            String raw, int min, int max, String label, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        return parseIntInRangeTrimmed(raw.strip(), min, max, label, span, path, diag);
    }

    static @Nullable Integer parseIntInRangeTrimmed(
            String trimmed, int min, int max, String label, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        Long parsed = ConditionExpr.parseStrictLongOrNull(trimmed);
        if (parsed == null) {
            diag.error(span, path, "Invalid integer for " + label + ": '" + trimmed + "'");
            return null;
        }
        long val = parsed;
        if (val < min || val > max) {
            diag.error(span, path, label + " out of range [" + min + ", " + max + "]: " + val);
            return null;
        }
        return (int) val;
    }

    public static boolean rejectSource(@Nullable String src, String verb, SourceSpan s, String p, ConfigDiagnostics d) {
        if (src == null) return false;
        d.error(s, p, "Action '" + verb + "' does not support '@" + src + "' source qualifier");
        return true;
    }

    public static @Nullable ActionNode err(ConfigDiagnostics diag, SourceSpan span, String path, String msg) {
        diag.error(span, path, msg);
        return null;
    }

    private static @Nullable Double parseOptionalBound(
            List<String> parts, int idx, double def, String label,
            SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (parts.size() <= idx) return def;
        String trimmed = parts.get(idx).strip();
        if (trimmed.isEmpty()) return def;
        Double parsed = ConditionExpr.parseFiniteDouble(trimmed);
        if (parsed == null) diag.error(span, path, "Invalid inc " + label + " bound");
        return parsed;
    }

    private static @Nullable Integer parseOptionalInt(
            List<String> parts, int idx, int def, int min, int max, String label,
            SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (parts.size() <= idx) return def;
        String trimmed = parts.get(idx).strip();
        if (trimmed.isEmpty()) return def;
        return parseIntInRangeTrimmed(trimmed, min, max, label, span, path, diag);
    }

    private static float parseStaticFloat(
            CompiledText expr, String raw, float min, float max, String label,
            SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (!expr.isStatic()) return 1.0F;
        Double val = ConditionExpr.parseFiniteDouble(raw);
        if (val == null || val < min || val > max) {
            diag.error(span, path, "Invalid sound " + label + " '" + raw + "' (expected [" + min + ", " + max + "])");
            return Float.NaN;
        }
        return val.floatValue();
    }
}
