package com.aether.engine.ui.view.internal;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.core.ViewAction;
import com.aether.engine.ui.view.core.ViewCondition;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Package-private argument parsers for navigation, data-source, and state {@link ViewAction} verbs. */
final class ViewActionArgParsers {

    private static final Map<String, ViewAction.ScrollOp> SCROLL_KEYWORDS = Map.of(
            "prev", ViewAction.ScrollOp.PREV,
            "up", ViewAction.ScrollOp.PREV,
            "next", ViewAction.ScrollOp.NEXT,
            "down", ViewAction.ScrollOp.NEXT,
            "first", ViewAction.ScrollOp.FIRST,
            "top", ViewAction.ScrollOp.FIRST,
            "last", ViewAction.ScrollOp.LAST,
            "bottom", ViewAction.ScrollOp.LAST
    );

    private ViewActionArgParsers() {}

    static @Nullable ViewAction parseOpen(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> tokens = splitShellTokens(arg, span, path, diag);
        if (tokens == null || tokens.isEmpty()) return err(diag, span, path, "open action requires target menu id");
        int idx = "silent".equalsIgnoreCase(tokens.get(0)) ? 1 : 0;
        boolean silent = idx == 1;
        if (idx >= tokens.size()) return err(diag, span, path, "open action requires target menu id");
        String targetToken = tokens.get(idx++);
        int at = targetToken.indexOf('@');
        String idRaw = at > 0 ? targetToken.substring(0, at) : targetToken;
        String layoutRaw = (at > 0 && at + 1 < targetToken.length()) ? targetToken.substring(at + 1) : null;
        if (idRaw.isBlank()) return err(diag, span, path, "Invalid open target '" + targetToken + "'");
        Map<String, CompiledRichText> args = parseKeyValues(tokens, idx, span, path, diag);
        return args == null ? null : new ViewAction.OpenView(
                silent, CompiledRichText.compile(idRaw), layoutRaw != null ? CompiledRichText.compile(layoutRaw) : null, args);
    }

    static @Nullable ViewAction parsePage(
            @Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        String trimmed = arg.strip();
        if (trimmed.isEmpty()) return err(diag, span, path, "page action requires prev|next|first|last|<number>");
        return switch (trimmed.toLowerCase(Locale.ROOT)) {
            case "prev" -> new ViewAction.Page(sourceId, ViewAction.PageOp.PREV, null);
            case "next" -> new ViewAction.Page(sourceId, ViewAction.PageOp.NEXT, null);
            case "first" -> new ViewAction.Page(sourceId, ViewAction.PageOp.FIRST, null);
            case "last" -> new ViewAction.Page(sourceId, ViewAction.PageOp.LAST, null);
            default -> {
                CompiledRichText expr = CompiledRichText.compile(trimmed);
                if (expr.isStatic()) {
                    Integer parsed = ViewCondition.parseStrictInt(trimmed);
                    if (parsed == null || parsed < 1) {
                        yield err(diag, span, path, "Invalid page target '" + trimmed + "' (expected >= 1)");
                    }
                }
                yield new ViewAction.Page(sourceId, ViewAction.PageOp.EXACT, expr);
            }
        };
    }

    static @Nullable ViewAction parseScroll(
            @Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        List<String> parts = splitWhitespace(arg);
        if (parts.isEmpty() || parts.size() > 2) {
            return err(diag, span, path, "scroll expects prev|up|next|down|first|top|last|bottom|+<n>|-<n>|<offset> [step]");
        }
        String first = parts.get(0);
        if (parts.size() == 1 && first.length() > 1 && (first.charAt(0) == '+' || first.charAt(0) == '-')) {
            return parseSignedScroll(sourceId, first.charAt(0) == '+', first.substring(1), span, path, diag);
        }
        ViewAction.ScrollOp op = SCROLL_KEYWORDS.get(first.toLowerCase(Locale.ROOT));
        if (op != null) return parseKeywordScroll(sourceId, op, first, parts, span, path, diag);
        return parseExactScroll(sourceId, parts, span, path, diag);
    }

    private static @Nullable ViewAction parseSignedScroll(
            @Nullable String sourceId, boolean forward, String rawStep, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        CompiledRichText step = compilePositiveScrollStep(rawStep, span, path, diag);
        if (step == null) return null;
        return new ViewAction.Scroll(sourceId, forward ? ViewAction.ScrollOp.NEXT : ViewAction.ScrollOp.PREV, step);
    }

    private static @Nullable ViewAction parseKeywordScroll(
            @Nullable String sourceId, ViewAction.ScrollOp op, String keyword, List<String> parts,
            SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (op == ViewAction.ScrollOp.FIRST || op == ViewAction.ScrollOp.LAST) {
            return parts.size() == 1
                    ? new ViewAction.Scroll(sourceId, op, null)
                    : err(diag, span, path, "scroll " + keyword + " takes no step argument");
        }
        if (parts.size() == 1) return new ViewAction.Scroll(sourceId, op, null);
        CompiledRichText step = compilePositiveScrollStep(parts.get(1), span, path, diag);
        return step == null ? null : new ViewAction.Scroll(sourceId, op, step);
    }

    private static @Nullable ViewAction parseExactScroll(
            @Nullable String sourceId, List<String> parts, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (parts.size() > 1) return err(diag, span, path, "Invalid scroll argument '" + String.join(" ", parts) + "'");
        String raw = parts.get(0);
        CompiledRichText expr = CompiledRichText.compile(raw);
        if (expr.isStatic()) {
            Integer parsed = ViewCondition.parseStrictInt(raw);
            if (parsed == null || parsed < 0) {
                return err(diag, span, path, "Invalid scroll offset '" + raw + "' (expected >= 0)");
            }
        }
        return new ViewAction.Scroll(sourceId, ViewAction.ScrollOp.EXACT, expr);
    }

    private static @Nullable CompiledRichText compilePositiveScrollStep(
            String raw, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        CompiledRichText expr = CompiledRichText.compile(raw);
        if (expr.isStatic()) {
            Integer parsed = ViewCondition.parseStrictInt(raw);
            if (parsed == null || parsed < 1) {
                diag.error(span, path, "Invalid scroll step '" + raw + "' (expected >= 1)");
                return null;
            }
        }
        return expr;
    }

    static @Nullable ViewAction parseFilter(
            @Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        String trimmed = arg.strip();
        if (trimmed.isEmpty()) return err(diag, span, path, "filter action requires a subcommand");
        int sp = indexOfWhitespace(trimmed, 0);
        String sub = (sp < 0 ? trimmed : trimmed.substring(0, sp)).toLowerCase(Locale.ROOT);
        String rest = sp < 0 ? "" : trimmed.substring(sp + 1).strip();
        return switch (sub) {
            case "clear" -> new ViewAction.Filter(sourceId, ViewAction.FilterOp.CLEAR, null, null);
            case "query" -> new ViewAction.Filter(sourceId, ViewAction.FilterOp.QUERY, null, CompiledRichText.compile(rest));
            case "category" -> parseFilterCategory(sourceId, rest, span, path, diag);
            case "sort" -> parseFilterSort(sourceId, rest, span, path, diag);
            case "tag" -> parseFilterTag(sourceId, rest, span, path, diag);
            default -> err(diag, span, path, "Unknown filter subcommand '" + sub + "'");
        };
    }

    static @Nullable ViewAction parseInc(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        String trimmed = arg.strip();
        int sp = indexOfWhitespace(trimmed, 0);
        if (sp <= 0) return err(diag, span, path, "inc expects '<key> <delta>[;<min>;<max>]'");
        String key = trimmed.substring(0, sp);
        List<String> parts = splitChar(trimmed.substring(sp + 1).strip(), ';');
        if (parts.isEmpty() || parts.size() > 3) return err(diag, span, path, "Invalid inc delta/bounds '" + arg + "'");
        String deltaRaw = parts.get(0).strip();
        Double delta = ViewCondition.parseFiniteDouble(deltaRaw);
        if (delta == null) return err(diag, span, path, "Invalid inc delta '" + deltaRaw + "'");
        Double min = parseOptionalBound(parts, 1, Double.NEGATIVE_INFINITY, "min", span, path, diag);
        Double max = parseOptionalBound(parts, 2, Double.POSITIVE_INFINITY, "max", span, path, diag);
        if (min == null || max == null) return null;
        if (min > max) return err(diag, span, path, "inc min bound exceeds max bound");
        boolean intStep = ViewCondition.isStrictInteger(deltaRaw)
                && (!Double.isFinite(min) || min == Math.rint(min)) && (!Double.isFinite(max) || max == Math.rint(max));
        return new ViewAction.IncVar(key, delta, intStep, min, max);
    }

    static List<String> splitChar(String s, char delim) {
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

    static List<String> splitWhitespace(String s) {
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

    static int indexOfWhitespace(String s, int from) {
        for (int i = from, n = s.length(); i < n; i++) if (Character.isWhitespace(s.charAt(i))) return i;
        return -1;
    }

    static String sanitizeCmd(String raw) {
        String cleaned = raw.replace('\r', ' ').replace('\n', ' ').strip();
        return cleaned.startsWith("/") ? cleaned.substring(1).strip() : cleaned;
    }

    static float parseFloat(String raw, float fallback) {
        Double parsed = ViewCondition.parseFiniteDouble(raw.strip());
        return parsed != null ? parsed.floatValue() : fallback;
    }

    static @Nullable ViewAction err(ConfigDiagnostics d, SourceSpan s, String p, String msg) {
        d.error(s, p, msg);
        return null;
    }

    private static @Nullable Double parseOptionalBound(
            List<String> parts, int idx, double def, String label, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (parts.size() <= idx || parts.get(idx).isBlank()) return def;
        Double parsed = ViewCondition.parseFiniteDouble(parts.get(idx).strip());
        if (parsed == null) diag.error(span, path, "Invalid inc " + label + " bound");
        return parsed;
    }

    private static @Nullable ViewAction parseFilterCategory(@Nullable String src, String rest, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rest.isEmpty()) return err(d, s, p, "filter category requires a value or 'clear'");
        return "clear".equalsIgnoreCase(rest) ? new ViewAction.Filter(src, ViewAction.FilterOp.CATEGORY_CLEAR, null, null)
                : new ViewAction.Filter(src, ViewAction.FilterOp.CATEGORY, null, CompiledRichText.compile(rest));
    }

    private static @Nullable ViewAction parseFilterSort(@Nullable String src, String rest, SourceSpan s, String p, ConfigDiagnostics d) {
        if (rest.isEmpty()) return err(d, s, p, "filter sort requires a key, 'toggle', or 'clear'");
        if ("clear".equalsIgnoreCase(rest)) return new ViewAction.Filter(src, ViewAction.FilterOp.SORT_CLEAR, null, null);
        if ("toggle".equalsIgnoreCase(rest)) return new ViewAction.Filter(src, ViewAction.FilterOp.SORT_TOGGLE, null, null);
        return new ViewAction.Filter(src, ViewAction.FilterOp.SORT, null, CompiledRichText.compile(rest));
    }

    private static @Nullable ViewAction parseFilterTag(@Nullable String src, String rest, SourceSpan s, String p, ConfigDiagnostics d) {
        int sp = indexOfWhitespace(rest, 0);
        if (sp <= 0) return err(d, s, p, "filter tag expects '<key> <value|clear>'");
        String key = rest.substring(0, sp);
        String val = rest.substring(sp + 1).strip();
        if (val.isEmpty()) return err(d, s, p, "filter tag requires a value or 'clear'");
        return "clear".equalsIgnoreCase(val) ? new ViewAction.Filter(src, ViewAction.FilterOp.TAG_CLEAR, CompiledRichText.compile(key), null)
                : new ViewAction.Filter(src, ViewAction.FilterOp.TAG, CompiledRichText.compile(key), CompiledRichText.compile(val));
    }

    private static @Nullable Map<String, CompiledRichText> parseKeyValues(List<String> tokens, int start, SourceSpan s, String p, ConfigDiagnostics d) {
        Map<String, CompiledRichText> out = new LinkedHashMap<>();
        for (int i = start, n = tokens.size(); i < n; i++) {
            String tok = tokens.get(i);
            int eq = tok.indexOf('=');
            if (eq <= 0) {
                d.error(s, p, "open argument must be 'key=value', got '" + tok + "'");
                return null;
            }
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
        if (quote != 0) {
            diag.error(span, path, "Unterminated quote in open action");
            return null;
        }
        return cur.toString();
    }
}
