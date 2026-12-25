package com.aether.core.execution;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.AssetKey;
import com.aether.core.registry.Holder;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure Java pre-compiled boolean condition AST supporting compile-time constant folding,
 * cost-ordered short-circuit chains, mathematical predicates, permission and numeric checks,
 * string operations, and registry-backed {@link Custom} conditions.
 */
@ThreadSafe
public sealed interface ConditionExpr permits
        ConditionExpr.Const,
        ConditionExpr.Not,
        ConditionExpr.And,
        ConditionExpr.Or,
        ConditionExpr.All,
        ConditionExpr.Any,
        ConditionExpr.MathTest,
        ConditionExpr.Perm,
        ConditionExpr.NumCheck,
        ConditionExpr.Truthy,
        ConditionExpr.Compare,
        ConditionExpr.StringOp,
        ConditionExpr.Custom {

    Const ALWAYS_TRUE = new Const(true);
    Const ALWAYS_FALSE = new Const(false);

    enum CompareOp { EQ, NEQ, GT, GTE, LT, LTE }

    enum StringOpKind { CONTAINS, STARTS_WITH, ENDS_WITH }

    boolean test(ExecutionContext ctx);

    static ConditionExpr parse(String expression) {
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        ConditionExpr parsed = ConditionParser.parse(expression, SourceSpan.ofSource("<condition>"), "", diagnostics);
        diagnostics.throwIfErrors("<condition>");
        return Objects.requireNonNull(parsed);
    }

    static @Nullable ConditionExpr parse(
            String expression, SourceSpan span, String path, ConfigDiagnostics diagnostics
    ) {
        return ConditionParser.parse(expression, span, path, diagnostics);
    }

    static YamlCodec<ConditionExpr> codec() {
        return codec(null);
    }

    static YamlCodec<ConditionExpr> codec(@Nullable AetherRegistry<ConditionType> registry) {
        return (node, diag) -> switch (node) {
            case YamlNode.Scalar sc -> ConditionParser.parse(sc.asString(), sc.span(), sc.path(), diag);
            case YamlNode.Mapping map -> decodeCustom(map, registry, diag);
            case YamlNode.Seq seq -> {
                diag.error(seq.span(), seq.path(), "Condition cannot be a YAML sequence");
                yield null;
            }
        };
    }

    private static @Nullable ConditionExpr decodeCustom(
            YamlNode.Mapping map, @Nullable AetherRegistry<ConditionType> registry, ConfigDiagnostics diag
    ) {
        if (registry == null) {
            diag.error(map.span(), map.path(), "Custom condition mapping requires a ConditionType registry");
            return null;
        }
        return map.read(diag, r -> {
            String rawType = r.req("type", YamlCodec.NON_BLANK_STRING);
            boolean inverted = r.opt("inverted", YamlCodec.BOOL, false);
            if (rawType == null) {
                return null;
            }
            AssetKey key = AssetKey.tryParse(rawType);
            if (key == null) {
                diag.error(map.span(), map.path() + ".type", "Invalid condition type key '" + rawType + "'");
                return null;
            }
            Holder.Reference<ConditionType> holder = registry.findHolder(key);
            if (holder == null) {
                diag.error(map.span(), map.path() + ".type", "Unknown condition type '" + rawType + "'");
                return null;
            }
            Map<String, CompiledText> argMap = new LinkedHashMap<>();
            for (var entry : map.entries().entrySet()) {
                String k = entry.getKey();
                if ("type".equals(k) || "inverted".equals(k)) {
                    continue;
                }
                if (entry.getValue() instanceof YamlNode.Scalar sc) {
                    argMap.put(k, CompiledText.compile(sc.asString()));
                } else {
                    diag.error(entry.getValue().span(), entry.getValue().path(),
                            "Custom condition argument '" + k + "' must be a scalar");
                }
            }
            return r.hasErrors() ? null : new Custom(holder, inverted, CompiledArgs.of(argMap));
        });
    }

    record Const(boolean value) implements ConditionExpr {
        @Override public boolean test(ExecutionContext ctx) { return value; }
    }

    record Not(ConditionExpr inner) implements ConditionExpr {
        public Not { Objects.requireNonNull(inner, "inner"); }
        @Override public boolean test(ExecutionContext ctx) { return !inner.test(ctx); }
    }

    record And(ConditionExpr left, ConditionExpr right) implements ConditionExpr {
        public And {
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(right, "right");
        }
        @Override public boolean test(ExecutionContext ctx) { return left.test(ctx) && right.test(ctx); }
    }

    record Or(ConditionExpr left, ConditionExpr right) implements ConditionExpr {
        public Or {
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(right, "right");
        }
        @Override public boolean test(ExecutionContext ctx) { return left.test(ctx) || right.test(ctx); }
    }

    record All(List<ConditionExpr> clauses) implements ConditionExpr {
        public All { clauses = List.copyOf(Objects.requireNonNull(clauses, "clauses")); }
        @Override
        public boolean test(ExecutionContext ctx) {
            for (int i = 0, n = clauses.size(); i < n; i++) {
                if (!clauses.get(i).test(ctx)) {
                    return false;
                }
            }
            return true;
        }
    }

    record Any(List<ConditionExpr> clauses) implements ConditionExpr {
        public Any { clauses = List.copyOf(Objects.requireNonNull(clauses, "clauses")); }
        @Override
        public boolean test(ExecutionContext ctx) {
            for (int i = 0, n = clauses.size(); i < n; i++) {
                if (clauses.get(i).test(ctx)) {
                    return true;
                }
            }
            return false;
        }
    }

    record MathTest(CompiledMathExpr expr) implements ConditionExpr {
        public MathTest { Objects.requireNonNull(expr, "expr"); }
        @Override public boolean test(ExecutionContext ctx) { return expr.evaluateBoolean(ctx); }
    }

    record Perm(CompiledText node) implements ConditionExpr {
        public Perm { Objects.requireNonNull(node, "node"); }
        @Override public boolean test(ExecutionContext ctx) { return ctx.hasPermission(ctx.eval(node)); }
    }

    record NumCheck(CompiledText expr, boolean integerOnly) implements ConditionExpr {
        public NumCheck { Objects.requireNonNull(expr, "expr"); }
        @Override
        public boolean test(ExecutionContext ctx) {
            String val = ctx.eval(expr).strip();
            return integerOnly ? isStrictInteger(val) : parseFiniteDouble(val) != null;
        }
    }

    record Truthy(CompiledText expr) implements ConditionExpr {
        public Truthy { Objects.requireNonNull(expr, "expr"); }
        @Override public boolean test(ExecutionContext ctx) { return "true".equalsIgnoreCase(ctx.eval(expr).strip()); }
    }

    record Compare(CompiledText left, CompareOp op, CompiledText right) implements ConditionExpr {
        public Compare {
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(right, "right");
        }

        @Override
        public boolean test(ExecutionContext ctx) {
            String l = ctx.eval(left);
            String r = ctx.eval(right);
            if (op == CompareOp.EQ) {
                return l.equals(r);
            }
            if (op == CompareOp.NEQ) {
                return !l.equals(r);
            }
            Double ln = parseFiniteDouble(l.strip());
            Double rn = parseFiniteDouble(r.strip());
            if (ln == null || rn == null) {
                return false;
            }
            double a = ln;
            double b = rn;
            return switch (op) {
                case GT -> a > b;
                case GTE -> a >= b;
                case LT -> a < b;
                case LTE -> a <= b;
                default -> false;
            };
        }
    }

    record StringOp(CompiledText left, StringOpKind op, CompiledText right) implements ConditionExpr {
        public StringOp {
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(right, "right");
        }

        @Override
        public boolean test(ExecutionContext ctx) {
            String l = ctx.eval(left);
            String r = ctx.eval(right);
            return switch (op) {
                case CONTAINS -> l.contains(r);
                case STARTS_WITH -> l.startsWith(r);
                case ENDS_WITH -> l.endsWith(r);
            };
        }
    }

    record Custom(Holder<ConditionType> type, boolean inverted, CompiledArgs args) implements ConditionExpr {
        public Custom {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(args, "args");
        }

        @Override
        public boolean test(ExecutionContext ctx) {
            ConditionType resolved = type.isBound() ? type.value() : null;
            boolean matched = resolved != null && resolved.test(ctx, args);
            return inverted != matched;
        }
    }

    static boolean isStrictInteger(String value) {
        if (value.isEmpty()) {
            return false;
        }
        int start = value.charAt(0) == '-' ? 1 : 0;
        if (start == value.length()) {
            return false;
        }
        for (int i = start, n = value.length(); i < n; i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        try {
            Long.parseLong(value);
            return true;
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    static @Nullable Integer parseStrictInt(String value) {
        if (!isStrictInteger(value)) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static @Nullable Double parseFiniteDouble(String value) {
        if (value.isEmpty()) {
            return null;
        }
        try {
            double parsed = Double.parseDouble(value);
            return Double.isFinite(parsed) ? parsed : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
