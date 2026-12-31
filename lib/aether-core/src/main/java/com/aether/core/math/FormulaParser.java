package com.aether.core.math;

import com.aether.core.math.FormulaNode.Binary;
import com.aether.core.math.FormulaNode.Call;
import com.aether.core.math.FormulaNode.Lit;
import com.aether.core.math.FormulaNode.Ternary;
import com.aether.core.math.FormulaNode.Unary;
import com.aether.core.math.FormulaNode.UnaryOp;
import com.aether.core.math.FormulaNode.Var;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Package-private recursive-descent parser compiling infix math and boolean expressions
 * into {@link FormulaNode} ASTs with strict nesting bounds.
 */
final class FormulaParser {

    private static final int MAX_PARSE_DEPTH = 64;
    private static final Map<String, Double> NAMED_CONSTANTS = Map.of(
            "pi", Math.PI,
            "tau", Math.PI * 2.0D,
            "e", Math.E,
            "true", 1.0D,
            "false", 0.0D
    );

    private final String src;
    private final int length;
    private final @Nullable Object2IntMap<String> fixedVars;
    private final @Nullable BiFunction<String, FormulaNode, FormulaNode> lookup;
    private int pos;
    private int parseDepth;

    private FormulaParser(String src, @Nullable Object2IntMap<String> fixedVars,
                          @Nullable BiFunction<String, FormulaNode, FormulaNode> lookup) {
        this.lookup = lookup;
        this.src = src;
        this.length = src.length();
        this.fixedVars = fixedVars;
    }

    static FormulaNode parse(String expression, @Nullable Object2IntMap<String> fixedVars) {
        return new FormulaParser(expression, fixedVars, null).parseRoot();
    }

    static FormulaNode parseRule(String expression, BiFunction<String, FormulaNode, FormulaNode> lookup) {
        return new FormulaParser(expression, null, lookup).parseRoot();
    }

    private FormulaNode parseRoot() {
        skipSpaces();
        if (pos >= length) throw error("Expression cannot be empty");
        FormulaNode root = parseTernary();
        skipSpaces();
        if (pos < length) throw error("Unexpected token '" + src.charAt(pos) + "'");
        return root;
    }

    private FormulaNode parseTernary() {
        FormulaNode cond = parseOr();
        if (!match('?')) {
            return cond;
        }
        enterDepth();
        try {
            FormulaNode trueExpr = parseTernary();
            if (!match(':')) {
                throw error("Expected ':' in ternary expression");
            }
            return new Ternary(cond, trueExpr, parseTernary());
        } finally {
            parseDepth--;
        }
    }

    private FormulaNode parseOr() {
        FormulaNode left = parseAnd();
        while (matchTwo('|', '|')) {
            left = new Binary(left, parseAnd(), FormulaOp.OR);
        }
        return left;
    }

    private FormulaNode parseAnd() {
        FormulaNode left = parseEquality();
        while (matchTwo('&', '&')) {
            left = new Binary(left, parseEquality(), FormulaOp.AND);
        }
        return left;
    }

    private FormulaNode parseEquality() {
        FormulaNode left = parseRelational();
        while (true) {
            if (matchTwo('=', '=')) {
                left = new Binary(left, parseRelational(), FormulaOp.EQ);
            } else if (matchTwo('!', '=')) {
                left = new Binary(left, parseRelational(), FormulaOp.NEQ);
            } else {
                return left;
            }
        }
    }

    private FormulaNode parseRelational() {
        FormulaNode left = parseAdditive();
        while (true) {
            if (matchTwo('>', '=')) {
                left = new Binary(left, parseAdditive(), FormulaOp.GTE);
            } else if (matchTwo('<', '=')) {
                left = new Binary(left, parseAdditive(), FormulaOp.LTE);
            } else if (match('>')) {
                left = new Binary(left, parseAdditive(), FormulaOp.GT);
            } else if (match('<')) {
                left = new Binary(left, parseAdditive(), FormulaOp.LT);
            } else {
                return left;
            }
        }
    }

    private FormulaNode parseAdditive() {
        FormulaNode left = parseMultiplicative();
        while (true) {
            if (match('+')) {
                left = new Binary(left, parseMultiplicative(), FormulaOp.ADD);
            } else if (match('-')) {
                left = new Binary(left, parseMultiplicative(), FormulaOp.SUB);
            } else {
                return left;
            }
        }
    }

    private FormulaNode parseMultiplicative() {
        FormulaNode left = parseUnary();
        while (true) {
            if (match('*')) {
                left = new Binary(left, parseUnary(), FormulaOp.MUL);
            } else if (match('/')) {
                left = new Binary(left, parseUnary(), FormulaOp.DIV);
            } else if (match('%')) {
                left = new Binary(left, parseUnary(), FormulaOp.MOD);
            } else {
                return left;
            }
        }
    }

    private FormulaNode parseUnary() {
        skipSpaces();
        if (match('+')) {
            return parseNestedUnary();
        }
        if (match('-')) {
            return new Unary(parseNestedUnary(), UnaryOp.NEG);
        }
        if (pos < length && src.charAt(pos) == '!' && !(pos + 1 < length && src.charAt(pos + 1) == '=')) {
            pos++;
            return new Unary(parseNestedUnary(), UnaryOp.NOT);
        }
        return parsePower();
    }

    private FormulaNode parsePower() {
        FormulaNode base = parsePrimary();
        return match('^') ? new Binary(base, parseNestedUnary(), FormulaOp.POW) : base;
    }

    private FormulaNode parseNestedUnary() {
        enterDepth();
        try {
            return parseUnary();
        } finally {
            parseDepth--;
        }
    }

    private FormulaNode parsePrimary() {
        skipSpaces();
        if (pos >= length) {
            throw error("Unexpected end of expression");
        }
        char ch = src.charAt(pos);
        if (ch == '(') {
            return parseGrouped();
        }
        if (ch == '{' && lookup == null) {
            return parseBraceVar();
        }
        if (isDigitOrDot(ch)) {
            return parseNumber();
        }
        if (isIdentStart(ch)) {
            return parseIdentifierOrCall();
        }
        throw error("Unexpected character '" + ch + "'");
    }

    private FormulaNode parseGrouped() {
        pos++;
        enterDepth();
        FormulaNode inner;
        try {
            inner = parseTernary();
        } finally {
            parseDepth--;
        }
        if (!match(')')) {
            throw error("Missing closing ')'");
        }
        return inner;
    }

    private FormulaNode parseBraceVar() {
        pos++;
        int nameStart = pos;
        while (pos < length && src.charAt(pos) != '}' && src.charAt(pos) != ':') {
            pos++;
        }
        String name = src.substring(nameStart, pos).strip();
        if (name.isEmpty()) {
            throw error("Empty variable name inside '{...}'");
        }
        double defVal = parseOptionalDefault();
        if (pos >= length || src.charAt(pos) != '}') {
            throw error("Unclosed '{' in variable reference");
        }
        pos++;
        return Double.isNaN(defVal) ? new Var(name) : new Var(name, defVal);
    }

    private double parseOptionalDefault() {
        if (pos + 1 >= length || src.charAt(pos) != ':' || src.charAt(pos + 1) != '-') {
            return Double.NaN;
        }
        pos += 2;
        int start = pos;
        if (pos < length && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) {
            pos++;
        }
        while (pos < length && isDigitOrDot(src.charAt(pos))) {
            pos++;
        }
        if (pos == start) {
            throw error("Missing numeric default after ':-'");
        }
        String raw = src.substring(start, pos);
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid default number '" + raw + "' at index " + start, ex);
        }
    }

    private FormulaNode parseNumber() {
        int start = pos;
        while (pos < length && isDigitOrDot(src.charAt(pos))) {
            pos++;
        }
        pos = scanExponent(pos);
        String raw = src.substring(start, pos);
        try {
            return new Lit(Double.parseDouble(raw));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Invalid number '" + raw + "' at index " + start, ex);
        }
    }

    private int scanExponent(int idx) {
        if (idx >= length || (src.charAt(idx) != 'e' && src.charAt(idx) != 'E')) {
            return idx;
        }
        int next = idx + 1;
        if (next < length && (src.charAt(next) == '+' || src.charAt(next) == '-')) {
            next++;
        }
        if (next >= length || !Character.isDigit(src.charAt(next))) {
            return idx;
        }
        while (next < length && Character.isDigit(src.charAt(next))) {
            next++;
        }
        return next;
    }

    private String parseIdentifier() {
        int start = pos;
        while (pos < length && isIdentPart(src.charAt(pos))) pos++;
        while (lookup != null && pos < length && src.charAt(pos) == '.') {
            pos++;
            if (pos == length || !isIdentStart(src.charAt(pos))) throw error("Expected a name after '.'");
            while (pos < length && isIdentPart(src.charAt(pos))) pos++;
        }
        return src.substring(start, pos);
    }

    private FormulaNode parseIdentifierOrCall() {
        int start = pos;
        String ident = parseIdentifier();
        if (match('(')) {
            return parseFunctionCall(ident, start);
        }
        Double constant = NAMED_CONSTANTS.get(ident.toLowerCase(Locale.ROOT));
        if (constant != null && (fixedVars == null || !fixedVars.containsKey(ident))) {
            return new Lit(constant);
        }
        return new Var(ident);
    }

    private FormulaNode parseFunctionCall(String name, int nameStart) {
        String lower = name.toLowerCase(Locale.ROOT);
        enterDepth();
        List<FormulaNode> args;
        try {
            args = parseCallArgs(name);
        } finally {
            parseDepth--;
        }
        if ("if".equals(lower)) {
            if (args.size() != 3) {
                throw new IllegalArgumentException("Function 'if' expects 3 argument(s), got " + args.size());
            }
            return new Ternary(args.get(0), args.get(1), args.get(2));
        }
        if (lookup != null && name.equals("lookup")) {
            if (args.size() != 2 || !(args.getFirst() instanceof Var table)) {
                throw error("Expected lookup(table, index)");
            }
            return lookup.apply(table.name(), args.get(1));
        }
        FormulaFn fn = FormulaFn.lookup(lower);
        if (lookup != null && fn == FormulaFn.RAND) throw error("Non-deterministic function " + name);
        if (fn == null) {
            throw new IllegalArgumentException("Unknown function '" + name + "' at index " + nameStart);
        }
        if (!fn.acceptsArity(args.size())) {
            throw new IllegalArgumentException(
                    "Function '" + name + "' expects " + fn.expectedArityText() + " argument(s), got " + args.size()
            );
        }
        return new Call(fn, List.copyOf(args));
    }

    private List<FormulaNode> parseCallArgs(String name) {
        List<FormulaNode> args = new ArrayList<>(3);
        if (match(')')) {
            return args;
        }
        while (true) {
            args.add(parseTernary());
            if (match(',')) {
                continue;
            }
            if (match(')')) {
                return args;
            }
            throw error("Expected ',' or ')' in call to '" + name + "'");
        }
    }

    private void enterDepth() {
        if (++parseDepth > MAX_PARSE_DEPTH) {
            throw error("Expression exceeds maximum nesting depth (" + MAX_PARSE_DEPTH + ")");
        }
    }

    private void skipSpaces() {
        while (pos < length && Character.isWhitespace(src.charAt(pos))) {
            pos++;
        }
    }

    private boolean match(char expected) {
        skipSpaces();
        if (pos < length && src.charAt(pos) == expected) {
            pos++;
            return true;
        }
        return false;
    }

    private boolean matchTwo(char first, char second) {
        skipSpaces();
        if (pos + 1 < length && src.charAt(pos) == first && src.charAt(pos + 1) == second) {
            pos += 2;
            return true;
        }
        return false;
    }

    private IllegalArgumentException error(String detail) {
        return new IllegalArgumentException(detail + " at index " + pos + " in '" + src + "'");
    }

    private static boolean isDigitOrDot(char c) { return (c >= '0' && c <= '9') || c == '.'; }
    private static boolean isIdentStart(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_'; }
    private static boolean isIdentPart(char c) { return isIdentStart(c) || (c >= '0' && c <= '9'); }
}
