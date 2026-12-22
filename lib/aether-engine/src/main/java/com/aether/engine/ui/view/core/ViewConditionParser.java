package com.aether.engine.ui.view.core;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.core.ViewCondition.CompareOp;
import com.aether.engine.ui.view.core.ViewCondition.StringOpKind;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;

/** Package-private recursive-descent parser compiling condition strings into {@link ViewCondition} ASTs. */
final class ViewConditionParser {

    private static final Map<String, StringOpKind> STRING_OPS = Map.of(
            "contains", StringOpKind.CONTAINS,
            "starts_with", StringOpKind.STARTS_WITH,
            "ends_with", StringOpKind.ENDS_WITH
    );

    private final String input;
    private final int length;
    private final SourceSpan span;
    private final String path;
    private final ConfigDiagnostics diag;
    private int pos;
    private boolean failed;

    private ViewConditionParser(String input, SourceSpan span, String path, ConfigDiagnostics diag) {
        this.input = input;
        this.length = input.length();
        this.span = span;
        this.path = path;
        this.diag = diag;
    }

    static @Nullable ViewCondition parse(String raw, SourceSpan span, String path, ConfigDiagnostics diag) {
        Objects.requireNonNull(raw, "raw");
        if (raw.isBlank()) return ViewCondition.ALWAYS_TRUE;
        ViewConditionParser parser = new ViewConditionParser(raw, span, path, diag);
        ViewCondition expr = parser.parseOr();
        parser.skipSpaces();
        if (!parser.failed && parser.pos < parser.length) {
            parser.error("Unexpected trailing token at index " + parser.pos + ": '" + raw.substring(parser.pos) + "'");
        }
        return parser.failed ? null : expr;
    }

    private ViewCondition parseOr() {
        ViewCondition left = parseAnd();
        while (!failed && consume("||")) {
            ViewCondition right = parseAnd();
            left = new ViewCondition.Or(left, right);
        }
        return left;
    }

    private ViewCondition parseAnd() {
        ViewCondition left = parseUnary();
        while (!failed && consume("&&")) {
            ViewCondition right = parseUnary();
            left = new ViewCondition.And(left, right);
        }
        return left;
    }

    private ViewCondition parseUnary() {
        skipSpaces();
        if (pos < length && input.charAt(pos) == '!' && !peek("!=")) {
            pos++;
            return new ViewCondition.Not(parseUnary());
        }
        return parsePrimary();
    }

    private ViewCondition parsePrimary() {
        skipSpaces();
        if (pos >= length) {
            error("Unexpected end of condition expression");
            return ViewCondition.ALWAYS_FALSE;
        }
        if (input.charAt(pos) == '(') {
            pos++;
            ViewCondition inner = parseOr();
            if (!consume(")")) error("Expected closing ')' in condition expression");
            return inner;
        }
        ViewCondition fn = tryParseCall();
        if (fn != null) return fn;
        return parseOperandOrComparison();
    }

    private @Nullable ViewCondition tryParseCall() {
        if (consumeWordCall("perm")) return new ViewCondition.Perm(parseCallArg("perm"));
        if (consumeWordCall("is_int")) return new ViewCondition.NumCheck(parseCallArg("is_int"), true);
        if (consumeWordCall("is_num")) return new ViewCondition.NumCheck(parseCallArg("is_num"), false);
        return null;
    }

    private ViewCondition parseOperandOrComparison() {
        boolean quoted = isQuote(peekChar());
        String leftRaw = readOperand();
        if (failed) return ViewCondition.ALWAYS_FALSE;
        CompareOp cmp = tryConsumeCompareOp();
        if (cmp != null) {
            String rightRaw = readOperand();
            return new ViewCondition.Compare(CompiledRichText.compile(leftRaw), cmp, CompiledRichText.compile(rightRaw));
        }
        StringOpKind strOp = tryConsumeStringOp();
        if (strOp != null) {
            String rightRaw = readOperand();
            return new ViewCondition.StringOp(CompiledRichText.compile(leftRaw), strOp, CompiledRichText.compile(rightRaw));
        }
        if (!quoted && "true".equalsIgnoreCase(leftRaw)) return ViewCondition.ALWAYS_TRUE;
        if (!quoted && "false".equalsIgnoreCase(leftRaw)) return ViewCondition.ALWAYS_FALSE;
        return new ViewCondition.Truthy(CompiledRichText.compile(leftRaw));
    }

    private CompiledRichText parseCallArg(String fnName) {
        skipSpaces();
        if (pos >= length) {
            error("Missing argument for " + fnName + "(...)");
            return CompiledRichText.compile("");
        }
        String arg = isQuote(input.charAt(pos)) ? readQuoted() : readCallBareArg();
        if (!consume(")")) error("Expected ')' closing " + fnName + "(...)");
        return CompiledRichText.compile(arg);
    }

    private String readCallBareArg() {
        int start = pos;
        int braces = 0;
        while (pos < length) {
            char c = input.charAt(pos);
            if (c == '{') braces++;
            else if (c == '}' && braces > 0) braces--;
            else if (c == ')' && braces == 0) break;
            pos++;
        }
        String val = input.substring(start, pos).strip();
        if (val.isEmpty()) error("Empty predicate argument");
        return val;
    }

    private String readOperand() {
        skipSpaces();
        if (pos >= length) {
            error("Expected operand in condition expression");
            return "";
        }
        if (isQuote(input.charAt(pos))) return readQuoted();
        return readBareToken();
    }

    private String readQuoted() {
        char quote = input.charAt(pos++);
        StringBuilder sb = new StringBuilder();
        while (pos < length) {
            char c = input.charAt(pos++);
            if (c == '\\' && pos < length) {
                sb.append(input.charAt(pos++));
                continue;
            }
            if (c == quote) return sb.toString();
            sb.append(c);
        }
        error("Unterminated string literal in condition");
        return sb.toString();
    }

    private String readBareToken() {
        int start = pos;
        int braces = 0;
        boolean inPercent = false;
        while (pos < length) {
            char c = input.charAt(pos);
            if (c == '{') braces++;
            else if (c == '}' && braces > 0) braces--;
            else if (c == '%' && braces == 0) inPercent = !inPercent;
            else if (braces == 0 && !inPercent && isTokenStop(c)) break;
            pos++;
        }
        if (pos == start) {
            error("Unexpected character '" + input.charAt(pos) + "' in condition");
            pos++;
            return "";
        }
        return input.substring(start, pos);
    }

    private @Nullable CompareOp tryConsumeCompareOp() {
        skipSpaces();
        if (consume("==")) return CompareOp.EQ;
        if (consume("!=")) return CompareOp.NEQ;
        if (consume(">=")) return CompareOp.GTE;
        if (consume("<=")) return CompareOp.LTE;
        if (consume(">")) return CompareOp.GT;
        if (consume("<")) return CompareOp.LT;
        return null;
    }

    private @Nullable StringOpKind tryConsumeStringOp() {
        skipSpaces();
        int saved = pos;
        while (pos < length && isWordChar(input.charAt(pos))) pos++;
        if (pos == saved) return null;
        String word = input.substring(saved, pos);
        StringOpKind op = STRING_OPS.get(word);
        if (op != null && (pos == length || Character.isWhitespace(input.charAt(pos)))) return op;
        pos = saved;
        return null;
    }

    private boolean consumeWordCall(String word) {
        int saved = pos;
        if (!input.regionMatches(pos, word, 0, word.length())) return false;
        int after = pos + word.length();
        if (after < length && isWordChar(input.charAt(after))) return false;
        pos = after;
        skipSpaces();
        if (pos < length && input.charAt(pos) == '(') {
            pos++;
            return true;
        }
        pos = saved;
        return false;
    }

    private boolean consume(String token) {
        skipSpaces();
        if (!peek(token)) return false;
        pos += token.length();
        return true;
    }

    private boolean peek(String token) { return input.regionMatches(pos, token, 0, token.length()); }
    private char peekChar() { return pos < length ? input.charAt(pos) : '\0'; }
    private void skipSpaces() { while (pos < length && Character.isWhitespace(input.charAt(pos))) pos++; }
    private static boolean isQuote(char c) { return c == '\'' || c == '"'; }
    private static boolean isWordChar(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_'; }
    private static boolean isTokenStop(char c) {
        return Character.isWhitespace(c) || c == '&' || c == '|' || c == '=' || c == '!' || c == '<' || c == '>' || c == '(' || c == ')';
    }

    private void error(String message) {
        if (!failed) {
            failed = true;
            diag.error(span, path, message);
        }
    }
}
