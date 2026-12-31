package com.aether.core.execution;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.execution.ConditionExpr.CompareOp;
import com.aether.core.execution.ConditionExpr.StringOpKind;
import com.aether.core.execution.ConditionScanner.Operand;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;

/**
 * Package-private recursive-descent parser compiling condition strings into optimized
 * {@link ConditionExpr} ASTs with integrated {@link CompiledMathExpr} arithmetic support.
 */
final class ConditionParser {

    private static final Map<String, StringOpKind> STRING_OPS = java.util.Arrays.stream(StringOpKind.values())
            .collect(java.util.stream.Collectors.toUnmodifiableMap(op -> op.name().toLowerCase(java.util.Locale.ROOT), op -> op));

    private final ConditionScanner scan;

    private ConditionParser(ConditionScanner scan) {
        this.scan = scan;
    }

    static @Nullable ConditionExpr parse(String raw, SourceSpan span, String path, ConfigDiagnostics diag) {
        Objects.requireNonNull(raw, "raw");
        if (raw.isBlank()) {
            return ConditionExpr.ALWAYS_TRUE;
        }
        ConditionScanner scanner = new ConditionScanner(raw, span, path, diag);
        ConditionParser parser = new ConditionParser(scanner);
        ConditionExpr expr = parser.parseOr();
        scanner.skipSpaces();
        if (!scanner.failed && scanner.pos < scanner.length) {
            scanner.error("Unexpected trailing token at index " + scanner.pos + ": '" + raw.substring(scanner.pos) + "'");
        }
        return scanner.failed ? null : ConditionOptimizer.optimize(expr);
    }

    private ConditionExpr parseOr() {
        ConditionExpr left = parseAnd();
        while (!scan.failed && scan.consume("||")) {
            left = new ConditionExpr.Or(left, parseAnd());
        }
        return left;
    }

    private ConditionExpr parseAnd() {
        ConditionExpr left = parseUnary();
        while (!scan.failed && scan.consume("&&")) {
            left = new ConditionExpr.And(left, parseUnary());
        }
        return left;
    }

    private ConditionExpr parseUnary() {
        scan.skipSpaces();
        if (scan.pos < scan.length && scan.input.charAt(scan.pos) == '!' && !scan.peek("!=")) {
            scan.pos++;
            return new ConditionExpr.Not(parseUnary());
        }
        return parsePrimary();
    }

    private ConditionExpr parsePrimary() {
        scan.skipSpaces();
        if (scan.pos >= scan.length) {
            scan.error("Unexpected end of condition expression");
            return ConditionExpr.ALWAYS_FALSE;
        }
        if (scan.input.charAt(scan.pos) == '(' && !scan.looksLikeMathGroup()) {
            scan.pos++;
            ConditionExpr inner = parseOr();
            if (!scan.consume(")")) {
                scan.error("Expected closing ')' in condition expression");
            }
            return inner;
        }
        ConditionExpr fn = tryParseCall();
        return fn != null ? fn : parseOperandOrComparison();
    }

    private @Nullable ConditionExpr tryParseCall() {
        if (consumeWordCall("perm")) {
            CompiledText permArg = parseCallArg("perm");
            if (permArg.isStatic() && permArg.evaluate(ExecutionContext.create()).isBlank()) {
                scan.error("Permission node in perm(...) must not be blank");
            }
            return new ConditionExpr.Perm(permArg);
        }
        if (consumeWordCall("is_int")) {
            return new ConditionExpr.NumCheck(parseCallArg("is_int"), true);
        }
        if (consumeWordCall("is_num")) {
            return new ConditionExpr.NumCheck(parseCallArg("is_num"), false);
        }
        if (consumeWordCall("math")) {
            return parseMathCallOrComparison();
        }
        return null;
    }

    private ConditionExpr parseMathCallOrComparison() {
        String body = readBalancedParenBody("math");
        if (scan.failed) {
            return ConditionExpr.ALWAYS_FALSE;
        }
        CompareOp cmp = tryConsumeCompareOp();
        if (cmp != null) {
            return buildComparison(new Operand(body, false, true), cmp, scan.readOperand());
        }
        return compileMathExpr(body);
    }

    private ConditionExpr parseOperandOrComparison() {
        Operand left = scan.readOperand();
        if (scan.failed) {
            return ConditionExpr.ALWAYS_FALSE;
        }
        CompareOp cmp = tryConsumeCompareOp();
        if (cmp != null) {
            return buildComparison(left, cmp, scan.readOperand());
        }
        StringOpKind strOp = tryConsumeStringOp();
        if (strOp != null) {
            Operand right = scan.readOperand();
            return new ConditionExpr.StringOp(
                    CompiledText.compile(left.raw()), strOp, CompiledText.compile(right.raw())
            );
        }
        return buildSingleOperand(left);
    }

    private ConditionExpr buildSingleOperand(Operand left) {
        if (left.arithmetic()) {
            return compileMathExpr(left.raw());
        }
        if (!left.quoted() && "true".equalsIgnoreCase(left.raw())) {
            return ConditionExpr.ALWAYS_TRUE;
        }
        if (!left.quoted() && "false".equalsIgnoreCase(left.raw())) {
            return ConditionExpr.ALWAYS_FALSE;
        }
        return new ConditionExpr.Truthy(CompiledText.compile(left.raw()));
    }

    private ConditionExpr buildComparison(Operand left, CompareOp cmp, Operand right) {
        if (scan.failed) {
            return ConditionExpr.ALWAYS_FALSE;
        }
        boolean ordering = cmp != CompareOp.EQ && cmp != CompareOp.NEQ;
        if (!left.quoted() && !right.quoted() && (left.arithmetic() || right.arithmetic() || ordering)) {
            return compileMathExpr("(" + left.raw() + ") " + opSymbol(cmp) + " (" + right.raw() + ")");
        }
        return new ConditionExpr.Compare(
                CompiledText.compile(left.raw()), cmp, CompiledText.compile(right.raw())
        );
    }

    private ConditionExpr compileMathExpr(String expression) {
        try {
            return new ConditionExpr.MathTest(CompiledMathExpr.compile(expression, false));
        } catch (IllegalArgumentException ex) {
            scan.error("Invalid math condition '" + expression + "': " + ex.getMessage());
            return ConditionExpr.ALWAYS_FALSE;
        }
    }

    private CompiledText parseCallArg(String fnName) {
        scan.skipSpaces();
        if (scan.pos >= scan.length) {
            scan.error("Missing argument for " + fnName + "(...)");
            return CompiledText.empty();
        }
        String arg = ConditionScanner.isQuote(scan.input.charAt(scan.pos))
                ? scan.readQuoted() : readCallBareArg();
        if (!scan.consume(")")) {
            scan.error("Expected ')' closing " + fnName + "(...)");
        }
        return CompiledText.compile(arg);
    }

    private String readBalancedParenBody(String fnName) {
        int start = scan.pos;
        int depth = 1;
        while (scan.pos < scan.length) {
            char c = scan.input.charAt(scan.pos++);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                String body = scan.input.substring(start, scan.pos - 1).strip();
                if (body.isEmpty()) {
                    scan.error("Empty argument for " + fnName + "(...)");
                }
                return body;
            }
        }
        scan.error("Expected ')' closing " + fnName + "(...)");
        return "";
    }

    private String readCallBareArg() {
        int start = scan.pos;
        int braces = 0;
        while (scan.pos < scan.length) {
            char c = scan.input.charAt(scan.pos);
            if (c == '{') {
                braces++;
            } else if (c == '}' && braces > 0) {
                braces--;
            } else if (c == ')' && braces == 0) {
                break;
            }
            scan.pos++;
        }
        String val = scan.input.substring(start, scan.pos).strip();
        if (val.isEmpty()) {
            scan.error("Empty predicate argument");
        }
        return val;
    }

    private @Nullable CompareOp tryConsumeCompareOp() {
        scan.skipSpaces();
        if (scan.consume("==")) return CompareOp.EQ;
        if (scan.consume("!=")) return CompareOp.NEQ;
        if (scan.consume(">=")) return CompareOp.GTE;
        if (scan.consume("<=")) return CompareOp.LTE;
        if (scan.consume(">")) return CompareOp.GT;
        if (scan.consume("<")) return CompareOp.LT;
        return null;
    }

    private @Nullable StringOpKind tryConsumeStringOp() {
        scan.skipSpaces();
        int saved = scan.pos;
        while (scan.pos < scan.length && ConditionScanner.isWordChar(scan.input.charAt(scan.pos))) {
            scan.pos++;
        }
        if (scan.pos == saved) {
            return null;
        }
        StringOpKind op = STRING_OPS.get(scan.input.substring(saved, scan.pos));
        if (op != null && (scan.pos == scan.length || Character.isWhitespace(scan.input.charAt(scan.pos)))) {
            return op;
        }
        scan.pos = saved;
        return null;
    }

    private boolean consumeWordCall(String word) {
        int saved = scan.pos;
        if (!scan.input.regionMatches(scan.pos, word, 0, word.length())) {
            return false;
        }
        int after = scan.pos + word.length();
        if (after < scan.length && ConditionScanner.isWordChar(scan.input.charAt(after))) {
            return false;
        }
        scan.pos = after;
        scan.skipSpaces();
        if (scan.pos < scan.length && scan.input.charAt(scan.pos) == '(') {
            scan.pos++;
            return true;
        }
        scan.pos = saved;
        return false;
    }

    private static String opSymbol(CompareOp op) {
        return switch (op) {
            case EQ -> "==";
            case NEQ -> "!=";
            case GT -> ">";
            case GTE -> ">=";
            case LT -> "<";
            case LTE -> "<=";
        };
    }
}
