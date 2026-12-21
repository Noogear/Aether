package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.engine.text.CompiledRichText;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Package-private compile-time argument parsers for parameterized {@link MenuAction} verbs. */
final class MenuActionArgParsers {

    private static final CompiledRichText DEFAULT_OK = CompiledRichText.compile("<green><lang:gui.yes>");
    private static final CompiledRichText DEFAULT_CANCEL = CompiledRichText.compile("<gray><lang:gui.no>");

    private MenuActionArgParsers() {}

    static @Nullable MenuAction parseOpen(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> tokens = splitShellTokens(arg, span, path, diag);
        if (tokens == null || tokens.isEmpty()) {
            diag.error(span, path, "open action requires target menu id");
            return null;
        }
        int idx = "silent".equalsIgnoreCase(tokens.get(0)) ? 1 : 0;
        boolean silent = idx == 1;
        if (idx >= tokens.size()) { diag.error(span, path, "open action requires target menu id"); return null; }
        String targetToken = tokens.get(idx++);
        int at = targetToken.indexOf('@');
        String idRaw = at > 0 ? targetToken.substring(0, at) : targetToken;
        String layoutRaw = (at > 0 && at + 1 < targetToken.length()) ? targetToken.substring(at + 1) : null;
        if (idRaw.isBlank()) { diag.error(span, path, "Invalid open target '" + targetToken + "'"); return null; }
        Map<String, CompiledRichText> args = parseKeyValues(tokens, idx, span, path, diag);
        return args == null ? null : new MenuAction.OpenMenu(
                silent, CompiledRichText.compile(idRaw), layoutRaw != null ? CompiledRichText.compile(layoutRaw) : null, args);
    }

    static @Nullable MenuAction parsePage(
            @Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        String trimmed = arg.strip();
        if (trimmed.isEmpty()) { diag.error(span, path, "page action requires prev|next|first|last|<number>"); return null; }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "prev" -> new MenuAction.Page(sourceId, MenuAction.PageOp.PREV, null);
            case "next" -> new MenuAction.Page(sourceId, MenuAction.PageOp.NEXT, null);
            case "first" -> new MenuAction.Page(sourceId, MenuAction.PageOp.FIRST, null);
            case "last" -> new MenuAction.Page(sourceId, MenuAction.PageOp.LAST, null);
            default -> {
                CompiledRichText expr = CompiledRichText.compile(trimmed);
                if (expr.isStatic() && (!MenuCondition.isStrictInteger(trimmed) || Integer.parseInt(trimmed) < 1)) {
                    diag.error(span, path, "Invalid page target '" + trimmed + "' (expected >= 1)");
                    yield null;
                }
                yield new MenuAction.Page(sourceId, MenuAction.PageOp.EXACT, expr);
            }
        };
    }

    static @Nullable MenuAction parseFilter(
            @Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        String trimmed = arg.strip();
        if (trimmed.isEmpty()) { diag.error(span, path, "filter action requires a subcommand"); return null; }
        int sp = indexOfWhitespace(trimmed, 0);
        String sub = (sp < 0 ? trimmed : trimmed.substring(0, sp)).toLowerCase(Locale.ROOT);
        String rest = sp < 0 ? "" : trimmed.substring(sp + 1).strip();
        return switch (sub) {
            case "clear" -> new MenuAction.Filter(sourceId, MenuAction.FilterOp.CLEAR, null, null);
            case "query" -> new MenuAction.Filter(sourceId, MenuAction.FilterOp.QUERY, null, CompiledRichText.compile(rest));
            case "category" -> parseFilterCategory(sourceId, rest, span, path, diag);
            case "sort" -> parseFilterSort(sourceId, rest, span, path, diag);
            case "tag" -> parseFilterTag(sourceId, rest, span, path, diag);
            default -> { diag.error(span, path, "Unknown filter subcommand '" + sub + "'"); yield null; }
        };
    }

    static @Nullable MenuAction parseSound(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = splitWhitespace(arg);
        if (parts.isEmpty() || parts.size() > 3) {
            diag.error(span, path, "sound expects '<key> [<vol> [<pitch>]]', got '" + arg + "'");
            return null;
        }
        CompiledRichText keyExpr = CompiledRichText.compile(parts.get(0));
        Key staticKey = keyExpr.isStatic() ? parseSoundKey(parts.get(0), span, path, diag) : null;
        if (keyExpr.isStatic() && staticKey == null) return null;
        String volRaw = parts.size() >= 2 ? parts.get(1) : "1.0", pitchRaw = parts.size() == 3 ? parts.get(2) : "1.0";
        CompiledRichText volExpr = CompiledRichText.compile(volRaw), pitchExpr = CompiledRichText.compile(pitchRaw);
        float staticVol = parseStaticFloat(volExpr, volRaw, 0.0F, MenuAction.MAX_SOUND_VOLUME, "volume", span, path, diag);
        float staticPitch = parseStaticFloat(pitchExpr, pitchRaw, 0.0F, MenuAction.MAX_SOUND_PITCH, "pitch", span, path, diag);
        return (Float.isNaN(staticVol) || Float.isNaN(staticPitch))
                ? null : new MenuAction.Sound(keyExpr, staticKey, volExpr, staticVol, pitchExpr, staticPitch);
    }

    static @Nullable MenuAction parsePrompt(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = splitChar(arg, ';');
        if (parts.size() < 3 || parts.size() > 5) {
            diag.error(span, path, "prompt expects '<var>;<title>;<label>[;<initial>;<maxLen>]'");
            return null;
        }
        String varKey = parts.get(0).strip();
        if (varKey.isEmpty()) { diag.error(span, path, "prompt variable name cannot be blank"); return null; }
        Integer maxLen = parts.size() == 5 && !parts.get(4).isBlank()
                ? parseIntInRange(parts.get(4).strip(), 1, MenuAction.MAX_PROMPT_LENGTH, "prompt maxLength", span, path, diag)
                : MenuAction.DEFAULT_PROMPT_LENGTH;
        if (maxLen == null) return null;
        return new MenuAction.Prompt(varKey, CompiledRichText.compile(parts.get(1)), CompiledRichText.compile(parts.get(2)),
                CompiledRichText.compile(parts.size() >= 4 ? parts.get(3) : ""), maxLen);
    }

    static @Nullable MenuAction parseConfirm(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = splitChar(arg, ';');
        if (parts.size() < 2 || parts.size() > 4) { diag.error(span, path, "confirm expects '<title>;<body>[;<ok>;<cancel>]'"); return null; }
        CompiledRichText ok = parts.size() >= 3 && !parts.get(2).isBlank() ? CompiledRichText.compile(parts.get(2)) : DEFAULT_OK;
        CompiledRichText cancel = parts.size() == 4 && !parts.get(3).isBlank() ? CompiledRichText.compile(parts.get(3)) : DEFAULT_CANCEL;
        return new MenuAction.Confirm(CompiledRichText.compile(parts.get(0)), CompiledRichText.compile(parts.get(1)), ok, cancel);
    }

    static @Nullable MenuAction parseTitle(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = splitChar(arg, ';');
        if (parts.isEmpty() || parts.size() > 5) { diag.error(span, path, "title expects '<title>[;<subtitle>[;<in>;<stay>;<out>]]'"); return null; }
        Integer in = parseOptionalInt(parts, 2, MenuAction.DEFAULT_TITLE_FADE_IN, 0, MenuAction.MAX_TITLE_FADE, "fadeIn", span, path, diag);
        Integer stay = parseOptionalInt(parts, 3, MenuAction.DEFAULT_TITLE_STAY, 0, MenuAction.MAX_TITLE_STAY, "stay", span, path, diag);
        Integer out = parseOptionalInt(parts, 4, MenuAction.DEFAULT_TITLE_FADE_OUT, 0, MenuAction.MAX_TITLE_FADE, "fadeOut", span, path, diag);
        if (in == null || stay == null || out == null) return null;
        return new MenuAction.Title(CompiledRichText.compile(parts.get(0)),
                CompiledRichText.compile(parts.size() >= 2 ? parts.get(1) : ""), in, stay, out);
    }

    private static boolean parseOptional(List<String> parts, int idx) {
        return parts.size() <= idx || parts.get(idx).isBlank();
    }

    static @Nullable Integer parseOptionalInt(
            List<String> parts, int idx, int def, int min, int max, String label,
            SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        return parseOptional(parts, idx) ? def : parseIntInRange(parts.get(idx).strip(), min, max, label, span, path, diag);
    }

    static @Nullable MenuAction parseInc(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        String trimmed = arg.strip();
        int sp = indexOfWhitespace(trimmed, 0);
        if (sp <= 0) { diag.error(span, path, "inc expects '<key> <delta>[;<min>;<max>]'"); return null; }
        String key = trimmed.substring(0, sp);
        List<String> parts = splitChar(trimmed.substring(sp + 1).strip(), ';');
        if (parts.isEmpty() || parts.size() > 3) { diag.error(span, path, "Invalid inc delta/bounds '" + arg + "'"); return null; }
        String deltaRaw = parts.get(0).strip();
        Double delta = MenuCondition.parseFiniteDouble(deltaRaw);
        if (delta == null) { diag.error(span, path, "Invalid inc delta '" + deltaRaw + "'"); return null; }
        Double min = parseOptionalBound(parts, 1, Double.NEGATIVE_INFINITY, "min", span, path, diag);
        Double max = parseOptionalBound(parts, 2, Double.POSITIVE_INFINITY, "max", span, path, diag);
        if (min == null || max == null) return null;
        if (min > max) { diag.error(span, path, "inc min bound exceeds max bound"); return null; }
        boolean intStep = MenuCondition.isStrictInteger(deltaRaw)
                && (!Double.isFinite(min) || min == Math.rint(min)) && (!Double.isFinite(max) || max == Math.rint(max));
        return new MenuAction.IncVar(key, delta, intStep, min, max);
    }

    private static @Nullable Double parseOptionalBound(
            List<String> parts, int idx, double def, String label, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (parts.size() <= idx || parts.get(idx).isBlank()) return def;
        Double parsed = MenuCondition.parseFiniteDouble(parts.get(idx).strip());
        if (parsed == null) diag.error(span, path, "Invalid inc " + label + " bound");
        return parsed;
    }

    static @Nullable Key parseSoundKeyOrNull(String raw) {
        String norm = raw.strip().toLowerCase(Locale.ROOT);
        int colon = norm.indexOf(':');
        String ns = colon > 0 ? norm.substring(0, colon) : "minecraft";
        String val = colon > 0 ? norm.substring(colon + 1) : norm;
        return (Key.parseableNamespace(ns) && Key.parseableValue(val)) ? Key.key(ns, val) : null;
    }

    static @Nullable Key parseSoundKey(String raw, SourceSpan span, String path, ConfigDiagnostics diag) {
        Key key = parseSoundKeyOrNull(raw);
        if (key != null) return key;
        diag.error(span, path, "Invalid sound key '" + raw + "'");
        return null;
    }

    static List<String> splitChar(String s, char delim) {
        List<String> out = new ArrayList<>(4);
        int start = 0, len = s.length();
        for (int i = 0; i < len; i++) {
            if (s.charAt(i) == delim) { out.add(s.substring(start, i)); start = i + 1; }
        }
        out.add(s.substring(start));
        return out;
    }

    static List<String> splitWhitespace(String s) {
        List<String> out = new ArrayList<>(4);
        int i = 0, len = s.length();
        while (i < len) {
            while (i < len && Character.isWhitespace(s.charAt(i))) i++;
            if (i >= len) break;
            int start = i;
            while (i < len && !Character.isWhitespace(s.charAt(i))) i++;
            out.add(s.substring(start, i));
        }
        return out;
    }

    static int indexOfWhitespace(String s, int from) {
        for (int i = from, n = s.length(); i < n; i++) if (Character.isWhitespace(s.charAt(i))) return i;
        return -1;
    }

    private static @Nullable MenuAction parseFilterCategory(@Nullable String src, String rest, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rest.isEmpty()) { d.error(s, p, "filter category requires a value or 'clear'"); return null; }
        return "clear".equalsIgnoreCase(rest) ? new MenuAction.Filter(src, MenuAction.FilterOp.CATEGORY_CLEAR, null, null)
                : new MenuAction.Filter(src, MenuAction.FilterOp.CATEGORY, null, CompiledRichText.compile(rest));
    }

    private static @Nullable MenuAction parseFilterSort(@Nullable String src, String rest, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rest.isEmpty()) { d.error(s, p, "filter sort requires a key, 'toggle', or 'clear'"); return null; }
        if ("clear".equalsIgnoreCase(rest)) return new MenuAction.Filter(src, MenuAction.FilterOp.SORT_CLEAR, null, null);
        if ("toggle".equalsIgnoreCase(rest)) return new MenuAction.Filter(src, MenuAction.FilterOp.SORT_TOGGLE, null, null);
        return new MenuAction.Filter(src, MenuAction.FilterOp.SORT, null, CompiledRichText.compile(rest));
    }

    private static @Nullable MenuAction parseFilterTag(@Nullable String src, String rest, SourceSpan s, String p, ConfigDiagnostics d) {
        int sp = indexOfWhitespace(rest, 0);
        if (sp <= 0) { d.error(s, p, "filter tag expects '<key> <value|clear>'"); return null; }
        String key = rest.substring(0, sp), val = rest.substring(sp + 1).strip();
        if (val.isEmpty()) { d.error(s, p, "filter tag requires a value or 'clear'"); return null; }
        return "clear".equalsIgnoreCase(val) ? new MenuAction.Filter(src, MenuAction.FilterOp.TAG_CLEAR, CompiledRichText.compile(key), null)
                : new MenuAction.Filter(src, MenuAction.FilterOp.TAG, CompiledRichText.compile(key), CompiledRichText.compile(val));
    }

    private static @Nullable Map<String, CompiledRichText> parseKeyValues(List<String> tokens, int start, SourceSpan s, String p, ConfigDiagnostics d) {
        Map<String, CompiledRichText> out = new LinkedHashMap<>();
        for (int i = start, n = tokens.size(); i < n; i++) {
            String tok = tokens.get(i);
            int eq = tok.indexOf('=');
            if (eq <= 0) { d.error(s, p, "open argument must be 'key=value', got '" + tok + "'"); return null; }
            out.put(tok.substring(0, eq), CompiledRichText.compile(tok.substring(eq + 1)));
        }
        return out;
    }

    private static @Nullable List<String> splitShellTokens(String s, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> out = new ArrayList<>(4);
        int[] cursor = {0};
        while (skipLeadingSpaces(s, cursor)) {
            String tok = readShellToken(s, cursor, span, path, diag);
            if (tok == null) return null;
            out.add(tok);
        }
        return out;
    }

    private static boolean skipLeadingSpaces(String s, int[] cursor) {
        while (cursor[0] < s.length() && Character.isWhitespace(s.charAt(cursor[0]))) cursor[0]++;
        return cursor[0] < s.length();
    }

    private static @Nullable String readShellToken(
            String s, int[] cursor, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        while (cursor[0] < s.length()) {
            char c = s.charAt(cursor[0]++);
            if (quote != 0) {
                if (c == '\\' && cursor[0] < s.length()) cur.append(s.charAt(cursor[0]++));
                else if (c == quote) quote = 0;
                else cur.append(c);
            } else if (c == '"' || c == '\'') quote = c;
            else if (Character.isWhitespace(c)) break;
            else cur.append(c);
        }
        if (quote != 0) { diag.error(span, path, "Unterminated quote in open action"); return null; }
        return cur.toString();
    }

    private static float parseStaticFloat(
            CompiledRichText expr, String raw, float min, float max, String label,
            SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (!expr.isStatic()) return 1.0F;
        Double val = MenuCondition.parseFiniteDouble(raw);
        if (val == null || val < min || val > max) {
            diag.error(span, path, "Invalid sound " + label + " '" + raw + "' (expected [" + min + ", " + max + "])");
            return Float.NaN;
        }
        return val.floatValue();
    }

    private static @Nullable Integer parseIntInRange(
            String raw, int min, int max, String label, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (!MenuCondition.isStrictInteger(raw)) { diag.error(span, path, "Invalid integer for " + label + ": '" + raw + "'"); return null; }
        long val = Long.parseLong(raw);
        if (val < min || val > max) { diag.error(span, path, label + " out of range [" + min + ", " + max + "]: " + val); return null; }
        return (int) val;
    }
}
