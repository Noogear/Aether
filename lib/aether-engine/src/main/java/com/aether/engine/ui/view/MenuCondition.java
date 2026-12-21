package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.function.Predicate;

/**
 * Pre-compiled boolean condition AST for declarative menus and action reaction blocks.
 * Supports short-circuit logical operators, dynamic {@code perm(...)} checks, {@code is_int}/{@code is_num}
 * predicates, string operations, and strict numeric ordering comparisons.
 */
@ThreadSafe
public sealed interface MenuCondition permits
        MenuCondition.Const,
        MenuCondition.Not,
        MenuCondition.And,
        MenuCondition.Or,
        MenuCondition.Perm,
        MenuCondition.NumCheck,
        MenuCondition.Truthy,
        MenuCondition.Compare,
        MenuCondition.StringOp {

    Const ALWAYS_TRUE = new Const(true);
    Const ALWAYS_FALSE = new Const(false);

    enum CompareOp { EQ, NEQ, GT, GTE, LT, LTE }

    enum StringOpKind { CONTAINS, STARTS_WITH, ENDS_WITH }

    /** Runtime evaluation context supplying placeholders, viewer, parameters, and permission checks. */
    record EvalContext(
            @Nullable PlaceholderService placeholders,
            @Nullable Player viewer,
            @Nullable TextParams params,
            @Nullable Predicate<String> permissionChecker
    ) {
        public static EvalContext of(@Nullable TextParams params) {
            return new EvalContext(null, null, params, null);
        }

        public String eval(CompiledRichText text) {
            return text.renderPlain(placeholders, viewer, viewer, params);
        }

        public boolean hasPermission(String node) {
            String trimmed = node.strip();
            if (trimmed.isEmpty()) return true;
            if (permissionChecker != null) return permissionChecker.test(trimmed);
            return viewer != null && viewer.hasPermission(trimmed);
        }
    }

    boolean test(EvalContext ctx);

    /** Parses a condition expression, throwing {@link ConfigDiagnostics.ValidationException} on syntax errors. */
    static MenuCondition parse(String expression) {
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        MenuCondition parsed = MenuConditionParser.parse(expression, SourceSpan.ofSource("<condition>"), "", diagnostics);
        diagnostics.throwIfErrors("<condition>");
        return Objects.requireNonNull(parsed);
    }

    /** Parses a condition expression recording syntax errors into {@code diagnostics}. */
    static @Nullable MenuCondition parse(
            String expression, SourceSpan span, String path, ConfigDiagnostics diagnostics
    ) {
        return MenuConditionParser.parse(expression, span, path, diagnostics);
    }

    record Const(boolean value) implements MenuCondition {
        @Override public boolean test(EvalContext ctx) { return value; }
    }

    record Not(MenuCondition inner) implements MenuCondition {
        public Not { Objects.requireNonNull(inner, "inner"); }
        @Override public boolean test(EvalContext ctx) { return !inner.test(ctx); }
    }

    record And(MenuCondition left, MenuCondition right) implements MenuCondition {
        public And { Objects.requireNonNull(left, "left"); Objects.requireNonNull(right, "right"); }
        @Override public boolean test(EvalContext ctx) { return left.test(ctx) && right.test(ctx); }
    }

    record Or(MenuCondition left, MenuCondition right) implements MenuCondition {
        public Or { Objects.requireNonNull(left, "left"); Objects.requireNonNull(right, "right"); }
        @Override public boolean test(EvalContext ctx) { return left.test(ctx) || right.test(ctx); }
    }

    record Perm(CompiledRichText node) implements MenuCondition {
        public Perm { Objects.requireNonNull(node, "node"); }
        @Override public boolean test(EvalContext ctx) { return ctx.hasPermission(ctx.eval(node)); }
    }

    record NumCheck(CompiledRichText expr, boolean integerOnly) implements MenuCondition {
        public NumCheck { Objects.requireNonNull(expr, "expr"); }

        @Override
        public boolean test(EvalContext ctx) {
            String val = ctx.eval(expr).strip();
            return integerOnly ? isStrictInteger(val) : parseFiniteDouble(val) != null;
        }
    }

    record Truthy(CompiledRichText expr) implements MenuCondition {
        public Truthy { Objects.requireNonNull(expr, "expr"); }
        @Override public boolean test(EvalContext ctx) { return "true".equalsIgnoreCase(ctx.eval(expr).strip()); }
    }

    record Compare(CompiledRichText left, CompareOp op, CompiledRichText right) implements MenuCondition {
        public Compare {
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(right, "right");
        }

        @Override
        public boolean test(EvalContext ctx) {
            String l = ctx.eval(left);
            String r = ctx.eval(right);
            if (op == CompareOp.EQ) return l.equals(r);
            if (op == CompareOp.NEQ) return !l.equals(r);
            Double ln = parseFiniteDouble(l.strip());
            Double rn = parseFiniteDouble(r.strip());
            if (ln == null || rn == null) return false;
            double a = ln, b = rn;
            return switch (op) {
                case GT -> a > b;
                case GTE -> a >= b;
                case LT -> a < b;
                case LTE -> a <= b;
                default -> false;
            };
        }
    }

    record StringOp(CompiledRichText left, StringOpKind op, CompiledRichText right) implements MenuCondition {
        public StringOp {
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(right, "right");
        }

        @Override
        public boolean test(EvalContext ctx) {
            String l = ctx.eval(left);
            String r = ctx.eval(right);
            return switch (op) {
                case CONTAINS -> l.contains(r);
                case STARTS_WITH -> l.startsWith(r);
                case ENDS_WITH -> l.endsWith(r);
            };
        }
    }

    static boolean isStrictInteger(String value) {
        if (value.isEmpty()) return false;
        int start = value.charAt(0) == '-' ? 1 : 0;
        if (start == value.length()) return false;
        for (int i = start, n = value.length(); i < n; i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        try {
            Long.parseLong(value);
            return true;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    static @Nullable Double parseFiniteDouble(String value) {
        if (value.isEmpty()) return null;
        try {
            double parsed = Double.parseDouble(value);
            return Double.isFinite(parsed) ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
