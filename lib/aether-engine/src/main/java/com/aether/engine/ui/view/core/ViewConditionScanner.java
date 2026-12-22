package com.aether.engine.ui.view.core;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;

/**
 * Package-private lexical scanner and balanced-expression reader for {@link ViewConditionParser}.
 */
final class ViewConditionScanner {

    record Operand(String raw, boolean quoted, boolean arithmetic) {}

    final String input;
    final int length;
    private final SourceSpan span;
    private final String path;
    private final ConfigDiagnostics diag;
    int pos;
    boolean failed;

    ViewConditionScanner(String input, SourceSpan span, String path, ConfigDiagnostics diag) {
        this.input = input;
        this.length = input.length();
        this.span = span;
        this.path = path;
        this.diag = diag;
    }

    Operand readOperand() {
        skipSpaces();
        if (pos >= length) {
            error("Expected operand in condition expression");
            return new Operand("", false, false);
        }
        if (isQuote(input.charAt(pos))) {
            return new Operand(readQuoted(), true, false);
        }
        return readValueOrArithmetic();
    }

    private Operand readValueOrArithmetic() {
        int start = pos;
        boolean arithmetic = false;
        boolean consumedAny = false;
        while (pos < length) {
            int beforeAtom = pos;
            if (!consumeValueAtom(consumedAny)) {
                break;
            }
            if (isMathAtom(beforeAtom, pos)) {
                arithmetic = true;
            }
            consumedAny = true;
            int afterAtom = pos;
            skipSpaces();
            if (isArithmeticOpAt(pos)) {
                pos++;
                skipSpaces();
                arithmetic = true;
            } else {
                pos = afterAtom;
                break;
            }
        }
        if (pos == start) {
            error("Unexpected character '" + input.charAt(pos) + "' in condition");
            pos++;
            return new Operand("", false, false);
        }
        return new Operand(input.substring(start, pos).strip(), false, arithmetic);
    }

    private boolean consumeValueAtom(boolean afterOp) {
        skipSpaces();
        if (pos >= length) {
            return false;
        }
        char c = input.charAt(pos);
        if (c == '(') {
            return consumeBalancedParens();
        }
        if (afterOp && (c == '+' || c == '-')) {
            pos++;
            return consumeValueAtom(true);
        }
        int start = pos;
        scanBareAtom(start);
        return pos > start;
    }

    private void scanBareAtom(int start) {
        int braces = 0;
        while (pos < length) {
            char c = input.charAt(pos);
            if (c == '{') {
                braces++;
                pos++;
            } else if (c == '}' && braces > 0) {
                braces--;
                pos++;
            } else if (braces == 0 && !advanceUnbracedChar(start, c)) {
                break;
            } else if (braces > 0) {
                pos++;
            }
        }
    }

    private boolean advanceUnbracedChar(int start, char c) {
        if (c == '%' && consumePlaceholderToken()) {
            return true;
        }
        if (c == '(' && pos > start && isIdentWord(start, pos)) {
            consumeBalancedParens();
            return true;
        }
        if (shouldStopBareAtom(start, c)) {
            return false;
        }
        pos++;
        return true;
    }

    private boolean shouldStopBareAtom(int start, char c) {
        if (isTokenStop(c) || c == '+' || c == '*' || c == '/' || c == '^' || c == '%') {
            return true;
        }
        if (c == '-' && pos > start) {
            char prev = input.charAt(pos - 1);
            char next = pos + 1 < length ? input.charAt(pos + 1) : '\0';
            boolean kebabWord = isWordChar(prev) && (isWordChar(next) || Character.isDigit(next));
            return !kebabWord;
        }
        return false;
    }

    private boolean consumePlaceholderToken() {
        int close = findPlaceholderClose(pos + 1);
        if (close < 0) {
            return false;
        }
        pos = close + 1;
        return true;
    }

    private int findPlaceholderClose(int from) {
        if (from >= length || !isWordChar(input.charAt(from))) {
            return -1;
        }
        boolean hasUnderscore = false;
        for (int i = from; i < length; i++) {
            char c = input.charAt(i);
            if (c == '%') {
                return hasUnderscore ? i : -1;
            }
            if (c == '_') {
                hasUnderscore = true;
            } else if (c <= ' ' || c == '<' || c == '>') {
                return -1;
            }
        }
        return -1;
    }

    boolean consumeBalancedParens() {
        if (pos >= length || input.charAt(pos) != '(') {
            return false;
        }
        int depth = 0;
        while (pos < length) {
            char c = input.charAt(pos++);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return true;
            }
        }
        error("Expected closing ')' in expression");
        return false;
    }

    boolean looksLikeMathGroup() {
        int close = findMatchingParen(pos);
        if (close < 0) {
            return false;
        }
        int next = close + 1;
        while (next < length && Character.isWhitespace(input.charAt(next))) {
            next++;
        }
        if (next >= length) {
            return false;
        }
        char c = input.charAt(next);
        return isArithmeticOpAt(next) || c == '>' || c == '<' || isEqualityStart(next, c);
    }

    private boolean isEqualityStart(int idx, char c) {
        return idx + 1 < length && ((c == '=' || c == '!') && input.charAt(idx + 1) == '=');
    }

    private int findMatchingParen(int openPos) {
        int depth = 0;
        for (int i = openPos; i < length; i++) {
            char c = input.charAt(i);
            if (c == '\'' || c == '"') {
                i = skipQuotedIndex(i, c);
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private int skipQuotedIndex(int start, char quote) {
        for (int i = start + 1; i < length; i++) {
            char c = input.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == quote) {
                return i;
            }
        }
        return length - 1;
    }

    String readQuoted() {
        char quote = input.charAt(pos++);
        StringBuilder sb = new StringBuilder();
        while (pos < length) {
            char c = input.charAt(pos++);
            if (c == '\\' && pos < length) {
                sb.append(input.charAt(pos++));
                continue;
            }
            if (c == quote) {
                return sb.toString();
            }
            sb.append(c);
        }
        error("Unterminated string literal in condition");
        return sb.toString();
    }

    boolean consume(String token) {
        skipSpaces();
        if (!peek(token)) {
            return false;
        }
        pos += token.length();
        return true;
    }

    boolean peek(String token) { return input.regionMatches(pos, token, 0, token.length()); }
    void skipSpaces() { while (pos < length && Character.isWhitespace(input.charAt(pos))) pos++; }
    static boolean isQuote(char c) { return c == '\'' || c == '"'; }
    static boolean isWordChar(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_'; }

    private boolean isMathAtom(int start, int end) {
        return start < end && (input.charAt(start) == '(' || input.charAt(end - 1) == ')');
    }

    private boolean isIdentWord(int start, int end) {
        for (int i = start; i < end; i++) {
            char c = input.charAt(i);
            if (!isWordChar(c) && !Character.isDigit(c)) {
                return false;
            }
        }
        return true;
    }

    private boolean isArithmeticOpAt(int idx) {
        if (idx >= length) {
            return false;
        }
        char c = input.charAt(idx);
        if (c == '+' || c == '-' || c == '*' || c == '/' || c == '^') {
            return true;
        }
        return c == '%' && findPlaceholderClose(idx + 1) < 0;
    }

    private static boolean isTokenStop(char c) {
        return Character.isWhitespace(c) || c == '&' || c == '|' || c == '=' || c == '!' || c == '<' || c == '>' || c == '(' || c == ')';
    }

    void error(String message) {
        if (!failed) {
            failed = true;
            diag.error(span, path, message);
        }
    }
}
