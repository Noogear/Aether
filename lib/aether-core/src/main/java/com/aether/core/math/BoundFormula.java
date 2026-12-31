package com.aether.core.math;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.DoubleUnaryOperator;
import java.util.function.IntToDoubleFunction;
import java.util.function.UnaryOperator;

/**
 * Scope-bound numeric expression over an arbitrary context {@code S}, backed directly by
 * {@link CompiledFormula}. Reuses the tiered constant, {@link Math#fma} affine, and bytecode
 * kernels of {@link FormulaEngine} while binding dynamic variables to primitive {@link DoubleInput}
 * readers and applying lazy short-circuit evaluation whenever branches are present.
 *
 * @param <S> runtime evaluation scope type
 */
@ThreadSafe
public sealed interface BoundFormula<S> permits
        BoundFormula.Const,
        BoundFormula.Bound1,
        BoundFormula.Bound2,
        BoundFormula.Bound3,
        BoundFormula.BoundN,
        BoundFormula.LazyN,
        BoundFormula.Mapped1 {

    /** Primitive scalar reader extracting one dynamic input from scope {@code S}. */
    @FunctionalInterface
    interface DoubleInput<S> {
        double read(S scope);
    }

    /**
     * Optional single-owner scope that reuses its indexed reader across lazy evaluations.
     * Nested formulas restore the enclosing bindings, including on evaluation failure.
     */
    abstract class Frame implements IntToDoubleFunction {
        private DoubleInput<?> @Nullable [] readers;

        @Override public final double applyAsDouble(int index) {
            if (readers == null) throw new IllegalStateException("No active formula");
            // evalLazy installs only readers bound to the exact scope instance passed to eval.
            @SuppressWarnings("unchecked")
            var reader = (DoubleInput<Frame>) readers[index];
            return reader.read(this);
        }
    }

    private static <S> double evalLazy(CompiledFormula formula, DoubleInput<S>[] inputs, S scope) {
        if (!(scope instanceof Frame frame)) return formula.evaluateLazy(index -> inputs[index].read(scope));
        var previous = frame.readers;
        try {
            frame.readers = inputs;
            return formula.evaluateLazy(frame);
        } finally {
            frame.readers = previous;
        }
    }

    /** Resolves a surviving dynamic variable name into a primitive {@link DoubleInput} reader. */
    @FunctionalInterface
    interface VariableResolver<S> {
        DoubleInput<S> resolve(String varName, Map<String, Double> constantVars);
    }

    Const<?> ZERO_CONST = new Const<>(0.0D);
    Const<?> ONE_CONST = new Const<>(1.0D);

    @SuppressWarnings("unchecked")
    static <S> Const<S> zero() {
        return (Const<S>) ZERO_CONST;
    }

    @SuppressWarnings("unchecked")
    static <S> Const<S> one() {
        return (Const<S>) ONE_CONST;
    }

    static <S> Const<S> constant(double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("Formula constant must be finite: " + value);
        }
        if (value == 0.0D) {
            return zero();
        }
        return value == 1.0D ? one() : new Const<>(value);
    }

    /** Binds an already-compiled {@link CompiledFormula} to positional {@link DoubleInput} readers. */
    static <S> BoundFormula<S> of(CompiledFormula formula, DoubleInput<S>[] inputs) {
        Objects.requireNonNull(formula, "formula");
        Objects.requireNonNull(inputs, "inputs");
        if (formula.isConstant()) {
            return constant(formula.constantValue());
        }
        boolean retainsArray = inputs.length == 0 || inputs.length >= 4 || formula.hasBranches();
        return ofTrusted(formula, retainsArray ? inputs.clone() : inputs);
    }

    private static <S> BoundFormula<S> ofTrusted(CompiledFormula formula, DoubleInput<S>[] inputs) {
        if (formula.hasBranches() && inputs.length > 0) {
            return new LazyN<>(formula, inputs);
        }
        return switch (inputs.length) {
            case 0 -> new BoundN<>(formula, inputs);
            case 1 -> new Bound1<>(formula, inputs[0]);
            case 2 -> new Bound2<>(formula, inputs[0], inputs[1]);
            case 3 -> new Bound3<>(formula, inputs[0], inputs[1], inputs[2]);
            default -> new BoundN<>(formula, inputs);
        };
    }

    /** Binds an arbitrary YAML/config scalar value (number, boolean, or formula string). */
    static <S> BoundFormula<S> bindObject(
            @Nullable Object raw,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            @Nullable UnaryOperator<String> preNormalize,
            @Nullable UnaryOperator<String> postInline,
            VariableResolver<S> resolver
    ) {
        validateBindArgs(constantVars, dynamicVarExprs, resolver);
        if (raw == null) {
            return constant(fallback);
        }
        if (raw instanceof Number n) {
            return constant(n.doubleValue());
        }
        if (raw instanceof Boolean b) {
            return b.booleanValue() ? one() : zero();
        }
        String text = raw.toString().strip();
        return text.isEmpty()
                ? constant(fallback)
                : bindTrimmed(text, convertTimeToTicks, constantVars, dynamicVarExprs, preNormalize, postInline, resolver);
    }

    /** Binds a duration scalar or formula expression into server ticks (20 ticks/s). */
    static <S> BoundFormula<S> bindDurationTicks(
            @Nullable Object raw,
            long fallbackTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            @Nullable UnaryOperator<String> preNormalize,
            @Nullable UnaryOperator<String> postInline,
            VariableResolver<S> resolver
    ) {
        validateBindArgs(constantVars, dynamicVarExprs, resolver);
        if (raw == null) {
            return constant(fallbackTicks);
        }
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            if (!Double.isFinite(v) || v < 0.0D) {
                throw new IllegalArgumentException("Duration ticks must be finite and non-negative: " + v);
            }
            return constant(v);
        }
        String text = raw.toString().strip();
        if (text.isEmpty()) {
            return constant(fallbackTicks);
        }
        long millis = UnitParser.scanDurationMillisTrimmed(text, 50L, true, false);
        if (millis >= 0L) {
            return constant(Math.round(millis / 50.0D));
        }
        return bindTrimmed(text, true, constantVars, dynamicVarExprs, preNormalize, postInline, resolver);
    }

    /** Binds a duration scalar or formula expression into milliseconds. */
    static <S> BoundFormula<S> bindDurationMillis(
            @Nullable Object raw,
            long fallbackMillis,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            @Nullable UnaryOperator<String> preNormalize,
            @Nullable UnaryOperator<String> postInline,
            VariableResolver<S> resolver
    ) {
        validateBindArgs(constantVars, dynamicVarExprs, resolver);
        if (raw == null) {
            return constant(fallbackMillis);
        }
        if (raw instanceof Number n) {
            double v = n.doubleValue();
            if (!Double.isFinite(v) || v < 0.0D) {
                throw new IllegalArgumentException("Duration millis must be finite and non-negative: " + v);
            }
            return constant(v);
        }
        String text = raw.toString().strip();
        if (text.isEmpty()) {
            return constant(fallbackMillis);
        }
        long millis = UnitParser.scanDurationMillisTrimmed(text, 1L, true, false);
        if (millis >= 0L) {
            return constant(millis);
        }
        return bindTrimmed(text, true, constantVars, dynamicVarExprs, preNormalize, postInline, resolver)
                .scaledBy(50.0D);
    }

    /** Convenience overload with no dynamic expression inlining or custom pre-normalizer. */
    static <S> BoundFormula<S> bind(
            @Nullable String rawExpr,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            VariableResolver<S> resolver
    ) {
        return bind(rawExpr, fallback, convertTimeToTicks, constantVars, Map.of(), null, null, resolver);
    }

    /** Normalizes, pre-bakes {@code constantVars}, and binds surviving dynamic variables via {@code resolver}. */
    static <S> BoundFormula<S> bind(
            @Nullable String rawExpr,
            double fallback,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            @Nullable UnaryOperator<String> preNormalize,
            @Nullable UnaryOperator<String> postInline,
            VariableResolver<S> resolver
    ) {
        validateBindArgs(constantVars, dynamicVarExprs, resolver);
        if (rawExpr == null) {
            return constant(fallback);
        }
        String trimmed = rawExpr.strip();
        if (trimmed.isEmpty()) {
            return constant(fallback);
        }
        return bindTrimmed(trimmed, convertTimeToTicks, constantVars, dynamicVarExprs, preNormalize, postInline, resolver);
    }

    @SuppressWarnings("unchecked")
    private static <S> BoundFormula<S> bindTrimmed(
            String trimmedExpr,
            boolean convertTimeToTicks,
            Map<String, Double> constantVars,
            Map<String, String> dynamicVarExprs,
            @Nullable UnaryOperator<String> preNormalize,
            @Nullable UnaryOperator<String> postInline,
            VariableResolver<S> resolver
    ) {
        String normalized = normalizeWithMacros(trimmedExpr, convertTimeToTicks, dynamicVarExprs, preNormalize, postInline);
        CompiledFormula compiled = FormulaEngine.bindConstantsTrusted(normalized, constantVars, true, List.of());
        if (compiled.isConstant()) {
            return constant(compiled.constantValue());
        }
        List<String> vars = compiled.variableNames();
        DoubleInput<S>[] inputs = (DoubleInput<S>[]) new DoubleInput<?>[vars.size()];
        for (int i = 0, n = vars.size(); i < n; i++) {
            inputs[i] = resolver.resolve(vars.get(i), constantVars);
        }
        return ofTrusted(compiled, inputs);
    }

    private static void validateBindArgs(
            Map<String, Double> constantVars, Map<String, String> dynamicVarExprs, VariableResolver<?> resolver
    ) {
        Objects.requireNonNull(constantVars, "constantVars");
        Objects.requireNonNull(dynamicVarExprs, "dynamicVarExprs");
        Objects.requireNonNull(resolver, "resolver");
    }

    /** Recursively inlines named dynamic sub-expressions with cycle protection up to depth 8. */
    static String inlineDynamicVars(String expr, Map<String, String> dynamicVars) {
        return UnitParser.inlineDynamicVars(expr, dynamicVars);
    }

    /** Returns ordered variable names surviving constant substitution in {@code normalizedExpr}. */
    static List<String> unresolvedVarNames(String normalizedExpr, Map<String, Double> constants) {
        Objects.requireNonNull(normalizedExpr, "normalizedExpr");
        Objects.requireNonNull(constants, "constants");
        return FormulaEngine.bindConstantsTrusted(normalizedExpr, constants, true, List.of()).referencedVariables();
    }

    private static String normalizeWithMacros(
            String trimmedExpr, boolean convertTimeToTicks, Map<String, String> dynamicVarExprs,
            @Nullable UnaryOperator<String> preNormalize, @Nullable UnaryOperator<String> postInline
    ) {
        String normalized = UnitParser.normalizeFormulaTrimmed(trimmedExpr, convertTimeToTicks, preNormalize);
        if (!dynamicVarExprs.isEmpty()) {
            normalized = UnitParser.inlineDynamicVarsTrusted(normalized, dynamicVarExprs);
            if (postInline != null) {
                normalized = postInline.apply(normalized);
            }
        }
        return normalized;
    }

    /** Evaluates this bound expression for {@code scope}. */
    double eval(S scope);

    default boolean isConstant() { return false; }
    default double constantValue() { return 0.0D; }
    default boolean evalBoolean(S scope) { return FormulaMath.isTruthy(eval(scope)); }

    default double evalClamped(S scope, double min, double max) {
        double v = eval(scope);
        return Double.isFinite(v) ? Math.max(min, Math.min(max, v)) : min;
    }

    default int evalInt(S scope, int min, int max) {
        double v = eval(scope);
        return Double.isFinite(v) ? Math.max(min, Math.min(max, (int) Math.round(v))) : min;
    }

    default long evalTicks(S scope, long minTicks) {
        double v = eval(scope);
        return Double.isFinite(v) ? Math.max(minTicks, Math.round(v)) : minTicks;
    }

    default long evalMillis(S scope, long minMillis) {
        double v = eval(scope);
        return Double.isFinite(v) ? Math.max(minMillis, Math.round(v)) : minMillis;
    }

    /** Returns an expression scaled by {@code factor}, folding constants eagerly. */
    default BoundFormula<S> scaledBy(double factor) {
        if (factor == 1.0D) {
            return this;
        }
        if (factor == 0.0D) {
            return zero();
        }
        return this instanceof Const<S>(double v) ? constant(v * factor) : new Mapped1<>(this, v -> v * factor);
    }

    /** Returns an expression clamped to {@code [min, max]}, folding constants eagerly. */
    default BoundFormula<S> clamped(double min, double max) {
        if (!Double.isFinite(min) || !Double.isFinite(max) || min > max) {
            throw new IllegalArgumentException("Invalid clamp bounds [" + min + ", " + max + "]");
        }
        if (this instanceof Const<S>(double v)) {
            return constant(Math.max(min, Math.min(max, v)));
        }
        return new Mapped1<>(this, v -> Double.isFinite(v) ? Math.max(min, Math.min(max, v)) : min);
    }

    /** Applies a unary transform eagerly for constants or wraps dynamically. */
    default BoundFormula<S> map(DoubleUnaryOperator op) {
        Objects.requireNonNull(op, "op");
        return this instanceof Const<S>(double v) ? constant(op.applyAsDouble(v)) : new Mapped1<>(this, op);
    }

    /** Constant pre-baked scalar value. */
    record Const<S>(double value) implements BoundFormula<S> {
        @Override @ZeroAlloc public double eval(S scope) { return value; }
        @Override public boolean isConstant() { return true; }
        @Override public double constantValue() { return value; }
    }

    /** Single-input bound {@link CompiledFormula}. */
    record Bound1<S>(CompiledFormula formula, DoubleInput<S> in0) implements BoundFormula<S> {
        @Override @ZeroAlloc public double eval(S scope) { return formula.evaluate(in0.read(scope)); }
    }

    /** Two-input bound {@link CompiledFormula}. */
    record Bound2<S>(CompiledFormula formula, DoubleInput<S> in0, DoubleInput<S> in1) implements BoundFormula<S> {
        @Override @ZeroAlloc public double eval(S scope) { return formula.evaluate(in0.read(scope), in1.read(scope)); }
    }

    /** Three-input bound {@link CompiledFormula}. */
    record Bound3<S>(CompiledFormula formula, DoubleInput<S> in0, DoubleInput<S> in1, DoubleInput<S> in2) implements BoundFormula<S> {
        @Override @ZeroAlloc public double eval(S scope) { return formula.evaluate(in0.read(scope), in1.read(scope), in2.read(scope)); }
    }

    /** Unary post-transform wrapper over an inner {@link BoundFormula}. */
    record Mapped1<S>(BoundFormula<S> inner, DoubleUnaryOperator op) implements BoundFormula<S> {
        @Override public double eval(S scope) { return op.applyAsDouble(inner.eval(scope)); }
    }

    /** Multi-input bound {@link CompiledFormula} for 0 or 4+ branchless variables. */
    final class BoundN<S> implements BoundFormula<S> {
        private final CompiledFormula formula;
        private final DoubleInput<S>[] inputs;

        BoundN(CompiledFormula formula, DoubleInput<S>[] inputs) {
            this.formula = formula;
            this.inputs = inputs;
        }

        public CompiledFormula formula() { return formula; }
        public int arity() { return inputs.length; }

        @Override
        public double eval(S scope) {
            DoubleInput<S>[] in = this.inputs;
            return switch (in.length) {
                case 0 -> formula.evaluateConstant();
                case 4 -> formula.evaluate(in[0].read(scope), in[1].read(scope), in[2].read(scope), in[3].read(scope));
                case 5 -> formula.evaluate(in[0].read(scope), in[1].read(scope), in[2].read(scope), in[3].read(scope), in[4].read(scope));
                case 6 -> formula.evaluate(in[0].read(scope), in[1].read(scope), in[2].read(scope), in[3].read(scope), in[4].read(scope), in[5].read(scope));
                default -> evalLazy(formula, in, scope);
            };
        }
    }

    /** Short-circuit lazy bound {@link CompiledFormula} reading inputs only when reached by control flow. */
    final class LazyN<S> implements BoundFormula<S> {
        private final CompiledFormula formula;
        private final DoubleInput<S>[] inputs;

        LazyN(CompiledFormula formula, DoubleInput<S>[] inputs) {
            this.formula = formula;
            this.inputs = inputs;
        }

        public CompiledFormula formula() { return formula; }
        public int arity() { return inputs.length; }

        @Override
        public double eval(S scope) {
            return evalLazy(formula, inputs, scope);
        }
    }
}
