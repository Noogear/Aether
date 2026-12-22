package com.aether.engine.ui.view.core;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.core.ViewCondition.CompareOp;
import com.aether.engine.ui.view.core.ViewCondition.StringOpKind;
import com.aether.engine.ui.view.core.ViewConditionScanner.Operand;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;

/**
 * Package-private recursive-descent parser compiling condition strings into optimized
 * {@link ViewCondition} ASTs with integrated {@link ViewMathExpr} arithmetic support.
 */
final class ViewConditionParser {

    private static final Map<String, StringOpKind> STRING_OPS = Map.of(
            "contains", StringOpKind.CONTAINS,
            "starts_with", StringOpKind.STARTS_WITH,
            "ends_with", StringOpKind.ENDS_WITH
    );

    private final ViewConditionScanner scan;

    private ViewConditionParser(ViewConditionScanner scan) {
        this.scan = scan;
    }

    static @Nullable ViewCondition parse(String raw, SourceSpan span, String path, ConfigDiagnostics diag) {
        Objects.requireNonNull(raw, "raw");
        if (raw.isBlank()) {
            return ViewCondition.ALWAYS_TRUE;
        }
        ViewConditionScanner scanner = new ViewConditionScanner(raw, span, path, diag);
        ViewConditionParser parser = new ViewConditionParser(scanner);
        ViewCondition expr = parser.parseOr();
        scanner.skipSpaces();
        if (!scanner.failed && scanner.pos < scanner.length) {
            scanner.error("Unexpected trailing token at index " + scanner.pos + ": '" + raw.substring(scanner.pos) + "'");
        }
        return scanner.failed ? null : ViewConditionOptimizer.optimize(expr);
    }

    private ViewCondition parseOr() {
        ViewCondition left = parseAnd();
        while (!scan.failed && scan.consume("||")) {
            left = new ViewCondition.Or(left, parseAnd());
        }
        return left;
    }

    private ViewCondition parseAnd() {
        ViewCondition left = parseUnary();
        while (!scan.failed && scan.consume("&&")) {
            left = new ViewCondition.And(left, parseUnary());
        }
        return left;
    }

    private ViewCondition parseUnary() {
        scan.skipSpaces();
        if (scan.pos < scan.length && scan.input.charAt(scan.pos) == '!' && !scan.peek("!=")) {
            scan.pos++;
            return new ViewCondition.Not(parseUnary());
        }
        return parsePrimary();
    }

    private ViewCondition parsePrimary() {
        scan.skipSpaces();
        if (scan.pos >= scan.length) {
            scan.error("Unexpected end of condition expression");
            return ViewCondition.ALWAYS_FALSE;
        }
        if (scan.input.charAt(scan.pos) == '(' && !scan.looksLikeMathGroup()) {
            scan.pos++;
            ViewCondition inner = parseOr();
            if (!scan.consume(")")) {
                scan.error("Expected closing ')' in condition expression");
            }
            return inner;
        }
        ViewCondition fn = tryParseCall();
        return fn != null ? fn : parseOperandOrComparison();
    }

    private @Nullable ViewCondition tryParseCall() {
        if (consumeWordCall("perm")) {
            return new ViewCondition.Perm(parseCallArg("perm"));
        }
        if (consumeWordCall("is_int")) {
            return new ViewCondition.NumCheck(parseCallArg("is_int"), true);
        }
        if (consumeWordCall("is_num")) {
            return new ViewCondition.NumCheck(parseCallArg("is_num"), false);
        }
        if (consumeWordCall("math")) {
            return parseMathCallOrComparison();
        }
        return null;
    }

    private ViewCondition parseMathCallOrComparison() {
        String body = readBalancedParenBody("math");
        if (scan.failed) {
            return ViewCondition.ALWAYS_FALSE;
        }
        CompareOp cmp = tryConsumeCompareOp();
        if (cmp != null) {
            return buildComparison(new Operand(body, false, true), cmp, scan.readOperand());
        }
        return compileMathExpr(body);
    }

    private ViewCondition parseOperandOrComparison() {
        Operand left = scan.readOperand();
        if (scan.failed) {
            return ViewCondition.ALWAYS_FALSE;
        }
        CompareOp cmp = tryConsumeCompareOp();
        if (cmp != null) {
            return buildComparison(left, cmp, scan.readOperand());
        }
        StringOpKind strOp = tryConsumeStringOp();
        if (strOp != null) {
            Operand right = scan.readOperand();
            return new ViewCondition.StringOp(
                    CompiledRichText.compile(left.raw()), strOp, CompiledRichText.compile(right.raw())
            );
        }
        return buildSingleOperand(left);
    }

    private ViewCondition buildSingleOperand(Operand left) {
        if (left.arithmetic()) {
            return compileMathExpr(left.raw());
        }
        if (!left.quoted() && "true".equalsIgnoreCase(left.raw())) {
            return ViewCondition.ALWAYS_TRUE;
        }
        if (!left.quoted() && "false".equalsIgnoreCase(left.raw())) {
            return ViewCondition.ALWAYS_FALSE;
        }
        return new ViewCondition.Truthy(CompiledRichText.compile(left.raw()));
    }

    private ViewCondition buildComparison(Operand left, CompareOp cmp, Operand right) {
        if (scan.failed) {
            return ViewCondition.ALWAYS_FALSE;
        }
        boolean ordering = cmp != CompareOp.EQ && cmp != CompareOp.NEQ;
        if (!left.quoted() && !right.quoted() && (left.arithmetic() || right.arithmetic() || ordering)) {
            return compileMathExpr("(" + left.raw() + ") " + opSymbol(cmp) + " (" + right.raw() + ")");
        }
        return new ViewCondition.Compare(
                CompiledRichText.compile(left.raw()), cmp, CompiledRichText.compile(right.raw())
        );
    }

    private ViewCondition compileMathExpr(String expression) {
        try {
            return new ViewCondition.MathTest(ViewMathExpr.compile(expression, false));
        } catch (IllegalArgumentException ex) {
            scan.error("Invalid math condition '" + expression + "': " + ex.getMessage());
            return ViewCondition.ALWAYS_FALSE;
        }
    }

    private CompiledRichText parseCallArg(String fnName) {
        scan.skipSpaces();
        if (scan.pos >= scan.length) {
            scan.error("Missing argument for " + fnName + "(...)");
            return CompiledRichText.compile("");
        }
        String arg = ViewConditionScanner.isQuote(scan.input.charAt(scan.pos))
                ? scan.readQuoted() : readCallBareArg();
        if (!scan.consume(")")) {
            scan.error("Expected ')' closing " + fnName + "(...)");
        }
        return CompiledRichText.compile(arg);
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
        while (scan.pos < scan.length && ViewConditionScanner.isWordChar(scan.input.charAt(scan.pos))) {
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
        if (after < scan.length && ViewConditionScanner.isWordChar(scan.input.charAt(after))) {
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
