package com.aether.core.math;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntToDoubleFunction;
import java.util.function.ToDoubleFunction;

/**
 * Immutable compiled mathematical and boolean formula backed by tiered specialization:
 * compile-time constants, hardware {@link Math#fma} affine kernels, and cached JVM bytecode
 * hidden classes with short-circuit lazy variable evaluation.
 */
@ThreadSafe
public final class CompiledFormula {

    /** Execution tier selected during algebraic pre-baking and compilation. */
    public enum Tier { CONSTANT, DIRECT_VAR, AFFINE, COMPILED }

    private final String expression;
    private final boolean safeMath;
    private final List<String> variableNames;
    private final List<String> referencedVariables;
    private final int variableCount;
    private final boolean hasBranches;
    private final FormulaKernel kernel;
    private final boolean constantOnly;
    private final double constantValue;

    CompiledFormula(
            String expression,
            boolean safeMath,
            List<String> variableNames,
            List<String> referencedVariables,
            boolean hasBranches,
            FormulaKernel kernel
    ) {
        this.expression = expression;
        this.safeMath = safeMath;
        this.variableNames = variableNames;
        this.referencedVariables = referencedVariables;
        this.variableCount = variableNames.size();
        this.hasBranches = hasBranches;
        this.kernel = kernel;
        this.constantOnly = kernel instanceof FormulaKernel.ConstKernel;
        this.constantValue = kernel instanceof FormulaKernel.ConstKernel(double v) ? v : 0.0D;
    }

    public String expression() { return expression; }
    public boolean isSafeMath() { return safeMath; }
    public List<String> variableNames() { return variableNames; }
    public List<String> referencedVariables() { return referencedVariables; }
    public int variableCount() { return variableCount; }
    public boolean hasBranches() { return hasBranches; }
    public Tier tier() { return kernel.tier(); }
    public boolean isConstant() { return constantOnly; }
    public double constantValue() { return constantValue; }
    public int maxStackDepth() { return 1; }
    public int variableIndex(String name) { return variableNames.indexOf(Objects.requireNonNull(name, "name")); }

    /** Pre-bakes known constant values into a newly simplified formula over {@code remainingDynamicVars}. */
    public CompiledFormula bindConstants(Map<String, Double> constants, String... remainingDynamicVars) {
        Objects.requireNonNull(constants, "constants");
        Objects.requireNonNull(remainingDynamicVars, "remainingDynamicVars");
        return FormulaEngine.bindConstantsTrusted(expression, constants, safeMath, List.of(remainingDynamicVars));
    }

    /** Evaluates a 0-variable or constant-folded formula directly. */
    @ZeroAlloc
    public double evaluateConstant() {
        if (constantOnly) {
            return constantValue;
        }
        requireAtMostVars(0);
        return kernel.eval0();
    }

    /** Evaluates a formula with at most 1 variable. */
    @ZeroAlloc
    public double evaluate(double v0) {
        requireAtMostVars(1);
        return kernel.eval1(v0);
    }

    /** Evaluates a formula with at most 2 variables. */
    @ZeroAlloc
    public double evaluate(double v0, double v1) {
        requireAtMostVars(2);
        return kernel.eval2(v0, v1);
    }

    /** Evaluates a formula with at most 3 variables. */
    @ZeroAlloc
    public double evaluate(double v0, double v1, double v2) {
        requireAtMostVars(3);
        return kernel.eval3(v0, v1, v2);
    }

    /** Evaluates a formula with at most 4 variables. */
    @ZeroAlloc
    public double evaluate(double v0, double v1, double v2, double v3) {
        requireAtMostVars(4);
        return kernel.eval4(v0, v1, v2, v3);
    }

    /** Evaluates a formula with at most 5 variables. */
    @ZeroAlloc
    public double evaluate(double v0, double v1, double v2, double v3, double v4) {
        requireAtMostVars(5);
        return kernel.eval5(v0, v1, v2, v3, v4);
    }

    /** Evaluates a formula with at most 6 variables. */
    @ZeroAlloc
    public double evaluate(double v0, double v1, double v2, double v3, double v4, double v5) {
        requireAtMostVars(6);
        return kernel.eval6(v0, v1, v2, v3, v4, v5);
    }

    /** Evaluates using positional values in a caller-provided array. */
    @ZeroAlloc
    public double evaluate(double... indexedValues) {
        Objects.requireNonNull(indexedValues, "indexedValues");
        if (indexedValues.length < variableCount) {
            throw new IllegalArgumentException(
                    "Expected at least " + variableCount + " variable(s) for '" + expression + "', got " + indexedValues.length
            );
        }
        return constantOnly ? constantValue : kernel.evalArray(indexedValues);
    }

    /** Evaluates using positional values and a caller-supplied scratch buffer. */
    @ZeroAlloc
    public double evaluateInto(double[] indexedValues, double[] scratchStack) {
        Objects.requireNonNull(scratchStack, "scratchStack");
        if (scratchStack.length < 1) {
            throw new IllegalArgumentException("Scratch stack length must be >= 1");
        }
        return evaluate(indexedValues);
    }

    /**
     * Evaluates lazily by variable index: variables in untaken short-circuit branches are never
     * read, and variables referenced multiple times are cached locally for at-most-once resolution.
     */
    @ZeroAlloc
    public double evaluateLazy(IntToDoubleFunction indexedReader) {
        Objects.requireNonNull(indexedReader, "indexedReader");
        return constantOnly ? constantValue : kernel.evalLazy(indexedReader);
    }

    /** Evaluates lazily using a name-based variable resolver. */
    public double evaluate(ToDoubleFunction<String> resolver) {
        Objects.requireNonNull(resolver, "resolver");
        if (constantOnly) {
            return constantValue;
        }
        return kernel.evalLazy(idx -> resolver.applyAsDouble(variableNames.get(idx)));
    }

    /** Evaluates lazily using a named variable map; missing variables default to {@code 0.0}. */
    public double evaluate(Map<String, Double> values) {
        return evaluate(values, 0.0D);
    }

    /** Evaluates lazily using a named variable map with an explicit fallback for absent keys. */
    public double evaluate(Map<String, Double> values, double defaultValue) {
        Objects.requireNonNull(values, "values");
        if (constantOnly) {
            return constantValue;
        }
        return kernel.evalLazy(idx -> {
            Double val = values.get(variableNames.get(idx));
            return val != null ? val : defaultValue;
        });
    }

    /** Evaluates a boolean formula using {@link #evaluateLazy(IntToDoubleFunction)}. */
    @ZeroAlloc
    public boolean evaluateBoolean(IntToDoubleFunction indexedReader) {
        return FormulaMath.isTruthy(evaluateLazy(indexedReader));
    }

    /** Evaluates a boolean formula using positional values. */
    @ZeroAlloc
    public boolean evaluateBoolean(double... indexedValues) {
        return FormulaMath.isTruthy(evaluate(indexedValues));
    }

    private void requireAtMostVars(int maxAllowed) {
        if (!constantOnly && variableCount > maxAllowed) {
            throw new IllegalArgumentException("Formula '" + expression + "' requires " + variableCount + " variables");
        }
    }

    @Override
    public String toString() {
        return "CompiledFormula[" + expression + "]";
    }
}
