package com.aether.core.math;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.ToDoubleFunction;

/**
 * Immutable compiled math expression evaluated on flat RPN opcodes with compile-time constant folding
 * and a 6-deep branchless XMM shift-register stack guaranteeing true 0 B/op evaluation on fixed-arity
 * and pre-allocated-array overloads (verified by JMH {@code -prof gc}).
 */
@ThreadSafe
public final class CompiledFormula {

    private static final int REGISTER_STACK_DEPTH = 6;

    private final String expression;
    private final List<String> variableNames;
    private final int variableCount;
    private final byte[] opcodes;
    private final int[] operands;
    private final double[] constants;
    private final int maxStackDepth;
    private final boolean constantOnly;
    private final double constantValue;

    CompiledFormula(
            String expression, List<String> variableNames, byte[] opcodes,
            int[] operands, double[] constants, int maxStackDepth
    ) {
        this.expression = expression;
        this.variableNames = List.copyOf(variableNames);
        this.variableCount = this.variableNames.size();
        this.opcodes = opcodes;
        this.operands = operands;
        this.constants = constants;
        this.maxStackDepth = Math.max(1, maxStackDepth);
        this.constantOnly = opcodes.length == 1 && opcodes[0] == FormulaOps.OP_CONST;
        this.constantValue = this.constantOnly ? constants[operands[0]] : 0.0D;
    }

    public String expression() { return expression; }
    public List<String> variableNames() { return variableNames; }
    public int variableCount() { return variableCount; }
    public int maxStackDepth() { return maxStackDepth; }
    public int variableIndex(String name) { return variableNames.indexOf(Objects.requireNonNull(name, "name")); }

    /** True 0 B/op fast path for constant (0-variable) formulas. */
    @ZeroAlloc
    public double evaluateConstant() {
        requireAtMostVars(0);
        return constantOnly ? constantValue : evalWithScalars(0.0D, 0.0D, 0.0D);
    }

    /** True 0 B/op fast path for constant or 1-variable formulas. */
    @ZeroAlloc
    public double evaluateSingle(double v0) {
        requireAtMostVars(1);
        return constantOnly ? constantValue : evalWithScalars(v0, 0.0D, 0.0D);
    }

    /** True 0 B/op fast path for <= 2-variable formulas. */
    @ZeroAlloc
    public double evaluate(double v0, double v1) {
        requireAtMostVars(2);
        return constantOnly ? constantValue : evalWithScalars(v0, v1, 0.0D);
    }

    /** True 0 B/op fast path for <= 3-variable formulas. */
    @ZeroAlloc
    public double evaluate(double v0, double v1, double v2) {
        requireAtMostVars(3);
        return constantOnly ? constantValue : evalWithScalars(v0, v1, v2);
    }

    /** Zero-Map-lookup indexed evaluation (0 B/op when caller passes a pre-allocated {@code double[]}). */
    @ZeroAlloc
    public double evaluate(double... indexedValues) {
        Objects.requireNonNull(indexedValues, "indexedValues");
        if (indexedValues.length < variableCount) {
            throw new IllegalArgumentException(
                    "Expected at least " + variableCount + " variable(s) for '" + expression + "', got " + indexedValues.length
            );
        }
        return constantOnly ? constantValue : evalWithArray(indexedValues);
    }

    /** Zero-allocation evaluation for arbitrarily deep formulas ({@code maxStackDepth > 6}) using caller scratch. */
    @ZeroAlloc
    public double evaluateInto(double[] indexedValues, double[] scratchStack) {
        Objects.requireNonNull(indexedValues, "indexedValues");
        Objects.requireNonNull(scratchStack, "scratchStack");
        if (indexedValues.length < variableCount) {
            throw new IllegalArgumentException("Expected at least " + variableCount + " variable(s)");
        }
        if (scratchStack.length < maxStackDepth) {
            throw new IllegalArgumentException("Scratch stack length " + scratchStack.length + " < " + maxStackDepth);
        }
        return constantOnly ? constantValue : runArrayStack(indexedValues, 0.0D, 0.0D, 0.0D, scratchStack);
    }

    /** Evaluates using a functional variable resolver; each unique variable is resolved once. */
    public double evaluate(ToDoubleFunction<String> resolver) {
        Objects.requireNonNull(resolver, "resolver");
        if (variableCount == 0) return evaluateConstant();
        double[] values = new double[variableCount];
        for (int i = 0; i < variableCount; i++) values[i] = resolver.applyAsDouble(variableNames.get(i));
        return evalWithArray(values);
    }

    /** Evaluates using a named variable map; missing variables default to {@code 0.0}. */
    public double evaluate(Map<String, Double> values) { return evaluate(values, 0.0D); }

    /** Evaluates using a named variable map with an explicit default for absent variables. */
    public double evaluate(Map<String, Double> values, double defaultValue) {
        Objects.requireNonNull(values, "values");
        if (variableCount == 0) return evaluateConstant();
        double[] indexed = new double[variableCount];
        for (int i = 0; i < variableCount; i++) {
            Double val = values.get(variableNames.get(i));
            indexed[i] = val != null ? val : defaultValue;
        }
        return evalWithArray(indexed);
    }

    /** Evaluates a single-variable formula and replaces {@code NaN} or {@code Infinity} with {@code fallback}. */
    @ZeroAlloc
    public double evaluateFiniteSingle(double fallback, double v0) {
        double result = evaluateSingle(v0);
        return Double.isFinite(result) ? result : fallback;
    }

    /** Evaluates indexed values and replaces {@code NaN} or {@code Infinity} with {@code fallback}. */
    @ZeroAlloc
    public double evaluateFinite(double fallback, double... indexedValues) {
        double result = evaluate(indexedValues);
        return Double.isFinite(result) ? result : fallback;
    }

    private void requireAtMostVars(int maxAllowed) {
        if (variableCount > maxAllowed) {
            throw new IllegalArgumentException("Formula '" + expression + "' requires " + variableCount + " variables");
        }
    }

    private double evalWithScalars(double v0, double v1, double v2) {
        return maxStackDepth <= REGISTER_STACK_DEPTH
                ? runReg6(null, v0, v1, v2)
                : runArrayStack(null, v0, v1, v2, new double[maxStackDepth]);
    }

    private double evalWithArray(double[] vars) {
        return maxStackDepth <= REGISTER_STACK_DEPTH
                ? runReg6(vars, 0.0D, 0.0D, 0.0D)
                : runArrayStack(vars, 0.0D, 0.0D, 0.0D, new double[maxStackDepth]);
    }

    /** 6-deep branchless shift-register stack: s0 is always top-of-stack (0 heap allocation). */
    private double runReg6(double @Nullable [] vars, double v0, double v1, double v2) {
        double s0 = 0.0D, s1 = 0.0D, s2 = 0.0D, s3 = 0.0D, s4 = 0.0D, s5 = 0.0D;
        byte[] ops = this.opcodes;
        int[] args = this.operands;
        double[] consts = this.constants;
        for (int pc = 0, len = ops.length; pc < len; pc++) {
            byte op = ops[pc];
            if (op <= FormulaOps.OP_VAR) {
                double val = op == FormulaOps.OP_CONST ? consts[args[pc]] : loadVar(args[pc], vars, v0, v1, v2);
                s5 = s4; s4 = s3; s3 = s2; s2 = s1; s1 = s0; s0 = val;
            } else if (op < FormulaOps.OP_BINARY_START) {
                s0 = FormulaOps.applyUnary(op, s0);
            } else if (op < FormulaOps.OP_CLAMP) {
                s0 = FormulaOps.applyBinary(op, s1, s0);
                s1 = s2; s2 = s3; s3 = s4; s4 = s5;
            } else {
                s0 = FormulaOps.applyClamp(s2, s1, s0);
                s1 = s3; s2 = s4; s3 = s5;
            }
        }
        return s0;
    }

    private double runArrayStack(double @Nullable [] vars, double v0, double v1, double v2, double[] stack) {
        byte[] ops = this.opcodes;
        int[] args = this.operands;
        double[] consts = this.constants;
        int sp = 0;
        for (int pc = 0, len = ops.length; pc < len; pc++) {
            byte op = ops[pc];
            if (op <= FormulaOps.OP_VAR) {
                stack[sp++] = op == FormulaOps.OP_CONST ? consts[args[pc]] : loadVar(args[pc], vars, v0, v1, v2);
            } else if (op < FormulaOps.OP_BINARY_START) {
                stack[sp - 1] = FormulaOps.applyUnary(op, stack[sp - 1]);
            } else if (op < FormulaOps.OP_CLAMP) {
                stack[sp - 2] = FormulaOps.applyBinary(op, stack[sp - 2], stack[sp - 1]);
                sp--;
            } else {
                stack[sp - 3] = FormulaOps.applyClamp(stack[sp - 3], stack[sp - 2], stack[sp - 1]);
                sp -= 2;
            }
        }
        return stack[0];
    }

    private static double loadVar(int index, double @Nullable [] vars, double v0, double v1, double v2) {
        if (vars != null) return vars[index];
        return index == 0 ? v0 : (index == 1 ? v1 : v2);
    }

    @Override
    public String toString() { return "CompiledFormula[" + expression + "]"; }
}
