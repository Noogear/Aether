package com.aether.engine.ui.view.internal;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionParser;
import com.aether.core.execution.CompiledText;
import com.aether.core.execution.ConditionExpr;
import com.aether.engine.ui.view.core.UiAction;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Package-private argument parsers for engine-internal {@link UiAction} verbs.
 */
final class UiActionArgParsers {

    private static final CompiledText DEFAULT_OK = CompiledText.compile("<green><lang:gui.yes>");
    private static final CompiledText DEFAULT_CANCEL = CompiledText.compile("<gray><lang:gui.no>");

    private static final Map<String, UiAction.ScrollOp> SCROLL_KEYWORDS = Map.of(
            "prev", UiAction.ScrollOp.PREV,
            "up", UiAction.ScrollOp.PREV,
            "next", UiAction.ScrollOp.NEXT,
            "down", UiAction.ScrollOp.NEXT,
            "first", UiAction.ScrollOp.FIRST,
            "top", UiAction.ScrollOp.FIRST,
            "last", UiAction.ScrollOp.LAST,
            "bottom", UiAction.ScrollOp.LAST
    );

    private UiActionArgParsers() {}

    static @Nullable ActionNode parseOpen(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> tokens = splitShellTokens(arg, span, path, diag);
        if (tokens == null || tokens.isEmpty()) {
            return err(diag, span, path, "open action requires target menu id");
        }
        int idx = "silent".equalsIgnoreCase(tokens.getFirst()) ? 1 : 0;
        boolean silent = idx == 1;
        if (idx >= tokens.size()) {
            return err(diag, span, path, "open action requires target menu id");
        }
        String targetToken = tokens.get(idx++);
        int at = targetToken.indexOf('@');
        String idRaw = at > 0 ? targetToken.substring(0, at) : targetToken;
        String layoutRaw = (at > 0 && at + 1 < targetToken.length()) ? targetToken.substring(at + 1) : null;
        if (idRaw.isBlank()) {
            return err(diag, span, path, "Invalid open target '" + targetToken + "'");
        }
        Map<String, CompiledText> args = parseKeyValues(tokens, idx, span, path, diag);
        if (args == null) {
            return null;
        }
        return new UiAction.OpenView(
                silent, CompiledText.compile(idRaw), layoutRaw != null ? CompiledText.compile(layoutRaw) : null, args
        );
    }

    static @Nullable ActionNode parsePage(
            @Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        String trimmed = arg.strip();
        if (trimmed.isEmpty()) {
            return err(diag, span, path, "page action requires prev|next|first|last|<number>");
        }
        return switch (trimmed.toLowerCase(Locale.ROOT)) {
            case "prev" -> new UiAction.Page(sourceId, UiAction.PageOp.PREV, null);
            case "next" -> new UiAction.Page(sourceId, UiAction.PageOp.NEXT, null);
            case "first" -> new UiAction.Page(sourceId, UiAction.PageOp.FIRST, null);
            case "last" -> new UiAction.Page(sourceId, UiAction.PageOp.LAST, null);
            default -> {
                CompiledText expr = CompiledText.compile(trimmed);
                if (expr.isStatic()) {
                    Integer parsed = ConditionExpr.parseStrictInt(trimmed);
                    if (parsed == null || parsed < 1) {
                        yield err(diag, span, path, "Invalid page target '" + trimmed + "' (expected >= 1)");
                    }
                }
                yield new UiAction.Page(sourceId, UiAction.PageOp.EXACT, expr);
            }
        };
    }

    static @Nullable ActionNode parseScroll(
            @Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        List<String> parts = ActionParser.splitWhitespace(arg);
        if (parts.isEmpty() || parts.size() > 2) {
            return err(diag, span, path, "scroll expects prev|up|next|down|first|top|last|bottom|+<n>|-<n>|<offset> [step]");
        }
        String first = parts.getFirst();
        if (parts.size() == 1 && first.length() > 1 && (first.charAt(0) == '+' || first.charAt(0) == '-')) {
            CompiledText step = compilePositiveStep(first.substring(1), span, path, diag);
            return step == null ? null : new UiAction.Scroll(
                    sourceId, first.charAt(0) == '+' ? UiAction.ScrollOp.NEXT : UiAction.ScrollOp.PREV, step
            );
        }
        UiAction.ScrollOp op = SCROLL_KEYWORDS.get(first.toLowerCase(Locale.ROOT));
        if (op != null) {
            return parseKeywordScroll(sourceId, op, first, parts, span, path, diag);
        }
        return parseExactScroll(sourceId, parts, span, path, diag);
    }

    static @Nullable ActionNode parseFilter(
            @Nullable String sourceId, String arg, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        String trimmed = arg.strip();
        if (trimmed.isEmpty()) {
            return err(diag, span, path, "filter action requires a subcommand");
        }
        int sp = ActionParser.indexOfWhitespace(trimmed, 0);
        String sub = (sp < 0 ? trimmed : trimmed.substring(0, sp)).toLowerCase(Locale.ROOT);
        String rest = sp < 0 ? "" : trimmed.substring(sp + 1).strip();
        return switch (sub) {
            case "clear" -> new UiAction.Filter(sourceId, UiAction.FilterOp.CLEAR, null, null);
            case "query" -> new UiAction.Filter(sourceId, UiAction.FilterOp.QUERY, null, CompiledText.compile(rest));
            case "category" -> parseFilterCategory(sourceId, rest, span, path, diag);
            case "sort" -> parseFilterSort(sourceId, rest, span, path, diag);
            case "tag" -> parseFilterTag(sourceId, rest, span, path, diag);
            default -> err(diag, span, path, "Unknown filter subcommand '" + sub + "'");
        };
    }

    static @Nullable ActionNode parsePrompt(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = ActionParser.splitChar(arg, ';');
        if (parts.size() < 3 || parts.size() > 5) {
            return err(diag, span, path, "prompt expects '<var>;<title>;<label>[;<initial>;<maxLen>]'");
        }
        String varKey = parts.getFirst().strip();
        if (varKey.isEmpty()) {
            return err(diag, span, path, "prompt variable name cannot be blank");
        }
        Integer maxLen = parts.size() == 5 && !parts.get(4).isBlank()
                ? parseIntInRange(parts.get(4).strip(), 1, UiAction.MAX_PROMPT_LENGTH, "prompt maxLength", span, path, diag)
                : UiAction.DEFAULT_PROMPT_LENGTH;
        if (maxLen == null) {
            return null;
        }
        return new UiAction.Prompt(
                varKey,
                CompiledText.compile(parts.get(1)),
                CompiledText.compile(parts.get(2)),
                CompiledText.compile(parts.size() >= 4 ? parts.get(3) : ""),
                maxLen
        );
    }

    static @Nullable ActionNode parseConfirm(String arg, SourceSpan span, String path, ConfigDiagnostics diag) {
        List<String> parts = ActionParser.splitChar(arg, ';');
        if (parts.size() < 2 || parts.size() > 4) {
            return err(diag, span, path, "confirm expects '<title>;<body>[;<ok>;<cancel>]'");
        }
        CompiledText ok = parts.size() >= 3 && !parts.get(2).isBlank() ? CompiledText.compile(parts.get(2)) : DEFAULT_OK;
        CompiledText cancel = parts.size() == 4 && !parts.get(3).isBlank() ? CompiledText.compile(parts.get(3)) : DEFAULT_CANCEL;
        return new UiAction.Confirm(CompiledText.compile(parts.getFirst()), CompiledText.compile(parts.get(1)), ok, cancel);
    }

    private static @Nullable ActionNode parseKeywordScroll(
            @Nullable String sourceId, UiAction.ScrollOp op, String keyword, List<String> parts,
            SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (op == UiAction.ScrollOp.FIRST || op == UiAction.ScrollOp.LAST) {
            return parts.size() == 1
                    ? new UiAction.Scroll(sourceId, op, null)
                    : err(diag, span, path, "scroll " + keyword + " takes no step argument");
        }
        if (parts.size() == 1) {
            return new UiAction.Scroll(sourceId, op, null);
        }
        CompiledText step = compilePositiveStep(parts.get(1), span, path, diag);
        return step == null ? null : new UiAction.Scroll(sourceId, op, step);
    }

    private static @Nullable ActionNode parseExactScroll(
            @Nullable String sourceId, List<String> parts, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (parts.size() > 1) {
            return err(diag, span, path, "Invalid scroll argument '" + String.join(" ", parts) + "'");
        }
        String raw = parts.getFirst();
        CompiledText expr = CompiledText.compile(raw);
        if (expr.isStatic()) {
            Integer parsed = ConditionExpr.parseStrictInt(raw);
            if (parsed == null || parsed < 0) {
                return err(diag, span, path, "Invalid scroll offset '" + raw + "' (expected >= 0)");
            }
        }
        return new UiAction.Scroll(sourceId, UiAction.ScrollOp.EXACT, expr);
    }

    private static @Nullable CompiledText compilePositiveStep(
            String raw, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        CompiledText expr = CompiledText.compile(raw);
        if (expr.isStatic()) {
            Integer parsed = ConditionExpr.parseStrictInt(raw);
            if (parsed == null || parsed < 1) {
                diag.error(span, path, "Invalid scroll step '" + raw + "' (expected >= 1)");
                return null;
            }
        }
        return expr;
    }

    private static @Nullable ActionNode parseFilterCategory(
            @Nullable String src, String rest, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (rest.isEmpty()) {
            return err(d, s, p, "filter category requires a value or 'clear'");
        }
        return "clear".equalsIgnoreCase(rest)
                ? new UiAction.Filter(src, UiAction.FilterOp.CATEGORY_CLEAR, null, null)
                : new UiAction.Filter(src, UiAction.FilterOp.CATEGORY, null, CompiledText.compile(rest));
    }

    private static @Nullable ActionNode parseFilterSort(
            @Nullable String src, String rest, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        if (rest.isEmpty()) {
            return err(d, s, p, "filter sort requires a key, 'toggle', or 'clear'");
        }
        if ("clear".equalsIgnoreCase(rest)) {
            return new UiAction.Filter(src, UiAction.FilterOp.SORT_CLEAR, null, null);
        }
        if ("toggle".equalsIgnoreCase(rest)) {
            return new UiAction.Filter(src, UiAction.FilterOp.SORT_TOGGLE, null, null);
        }
        return new UiAction.Filter(src, UiAction.FilterOp.SORT, null, CompiledText.compile(rest));
    }

    private static @Nullable ActionNode parseFilterTag(
            @Nullable String src, String rest, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        int sp = ActionParser.indexOfWhitespace(rest, 0);
        if (sp <= 0) {
            return err(d, s, p, "filter tag expects '<key> <value|clear>'");
        }
        String key = rest.substring(0, sp);
        String val = rest.substring(sp + 1).strip();
        if (val.isEmpty()) {
            return err(d, s, p, "filter tag requires a value or 'clear'");
        }
        return "clear".equalsIgnoreCase(val)
                ? new UiAction.Filter(src, UiAction.FilterOp.TAG_CLEAR, CompiledText.compile(key), null)
                : new UiAction.Filter(src, UiAction.FilterOp.TAG, CompiledText.compile(key), CompiledText.compile(val));
    }

    private static @Nullable Map<String, CompiledText> parseKeyValues(
            List<String> tokens, int start, SourceSpan s, String p, ConfigDiagnostics d
    ) {
        Map<String, CompiledText> out = new LinkedHashMap<>();
        for (int i = start, n = tokens.size(); i < n; i++) {
            String tok = tokens.get(i);
            int eq = tok.indexOf('=');
            if (eq <= 0) {
                d.error(s, p, "open argument must be 'key=value', got '" + tok + "'");
                return null;
            }
            out.put(tok.substring(0, eq), CompiledText.compile(tok.substring(eq + 1)));
        }
        return out;
    }

    private static @Nullable List<String> splitShellTokens(
            String s, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        List<String> out = new ArrayList<>(4);
        int[] cursor = {0};
        while (skipSpaces(s, cursor)) {
            String tok = readShellToken(s, cursor, span, path, diag);
            if (tok == null) {
                return null;
            }
            out.add(tok);
        }
        return out;
    }

    private static boolean skipSpaces(String s, int[] cursor) {
        while (cursor[0] < s.length() && Character.isWhitespace(s.charAt(cursor[0]))) {
            cursor[0]++;
        }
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
                if (c == '\\' && cursor[0] < s.length()) {
                    cur.append(s.charAt(cursor[0]++));
                } else if (c == quote) {
                    quote = 0;
                } else {
                    cur.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                break;
            } else {
                cur.append(c);
            }
        }
        if (quote != 0) {
            diag.error(span, path, "Unterminated quote in open action");
            return null;
        }
        return cur.toString();
    }

    private static @Nullable Integer parseIntInRange(
            String raw, int min, int max, String label, SourceSpan span, String path, ConfigDiagnostics diag
    ) {
        if (!ConditionExpr.isStrictInteger(raw)) {
            diag.error(span, path, "Invalid integer for " + label + ": '" + raw + "'");
            return null;
        }
        long val = Long.parseLong(raw);
        if (val < min || val > max) {
            diag.error(span, path, label + " out of range [" + min + ", " + max + "]: " + val);
            return null;
        }
        return (int) val;
    }

    private static @Nullable ActionNode err(ConfigDiagnostics diag, SourceSpan span, String path, String msg) {
        diag.error(span, path, msg);
        return null;
    }
}
