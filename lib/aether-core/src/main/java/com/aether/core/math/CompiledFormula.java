package com.aether.core.math;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.ToDoubleFunction;

/**
 * Immutable compiled math expression evaluated on a flat stack-based RPN bytecode array
 * with zero reflection, zero AST node traversal, and zero per-evaluation heap allocation
 * on indexed overloads.
 */
@ThreadSafe
public final class CompiledFormula {

    private final String expression;
    private final List<String> variableNames;
    private final byte[] opcodes;
    private final int[] operands;
    private final double[] constants;
    private final int maxStackDepth;

    CompiledFormula(
            String expression,
            List<String> variableNames,
            byte[] opcodes,
            int[] operands,
            double[] constants,
            int maxStackDepth
    ) {
        this.expression = expression;
        this.variableNames = List.copyOf(variableNames);
        this.opcodes = opcodes;
        this.operands = operands;
        this.constants = constants;
        this.maxStackDepth = Math.max(1, maxStackDepth);
    }

    public String expression() {
        return expression;
    }

    public List<String> variableNames() {
        return variableNames;
    }

    public int variableCount() {
        return variableNames.size();
    }

    public int variableIndex(String name) {
        return variableNames.indexOf(Objects.requireNonNull(name, "name"));
    }

    /** Zero-Map-lookup indexed evaluation; indices correspond to {@link #variableNames()}. */
    @ZeroAlloc
    public double evaluate(double... indexedValues) {
        Objects.requireNonNull(indexedValues, "indexedValues");
        if (indexedValues.length < variableNames.size()) {
            throw new IllegalArgumentException(
                    "Expected at least " + variableNames.size() + " variable(s) for '" + expression
                            + "', got " + indexedValues.length
            );
        }
        return runRpn(indexedValues);
    }

    /** Zero-varargs fast path for constant (0-var) or single-variable (1-var) formulas. */
    @ZeroAlloc
    public double evaluateSingle(double singleValue) {
        if (variableNames.size() > 1) {
            throw new IllegalArgumentException(
                    "Formula '" + expression + "' requires " + variableNames.size() + " variables"
            );
        }
        double[] stack = new double[maxStackDepth];
        int sp = 0;
        for (int pc = 0, len = opcodes.length; pc < len; pc++) {
            sp = stepInstruction(opcodes[pc], operands[pc], stack, sp, null, singleValue);
        }
        return stack[0];
    }

    /** Evaluates using a functional variable resolver; each unique variable is resolved once. */
    public double evaluate(ToDoubleFunction<String> resolver) {
        Objects.requireNonNull(resolver, "resolver");
        int count = variableNames.size();
        if (count == 0) {
            return evaluateSingle(0.0D);
        }
        double[] values = new double[count];
        for (int i = 0; i < count; i++) {
            values[i] = resolver.applyAsDouble(variableNames.get(i));
        }
        return runRpn(values);
    }

    /** Evaluates using a named variable map; missing variables default to {@code 0.0}. */
    public double evaluate(Map<String, Double> values) {
        return evaluate(values, 0.0D);
    }

    /** Evaluates using a named variable map with an explicit default for absent variables. */
    public double evaluate(Map<String, Double> values, double defaultValue) {
        Objects.requireNonNull(values, "values");
        int count = variableNames.size();
        if (count == 0) {
            return evaluateSingle(0.0D);
        }
        double[] indexed = new double[count];
        for (int i = 0; i < count; i++) {
            Double val = values.get(variableNames.get(i));
            indexed[i] = val != null ? val : defaultValue;
        }
        return runRpn(indexed);
    }

    /** Evaluates indexed values and replaces {@code NaN} or {@code Infinity} with {@code fallback}. */
    @ZeroAlloc
    public double evaluateFinite(double fallback, double... indexedValues) {
        double result = evaluate(indexedValues);
        return Double.isFinite(result) ? result : fallback;
    }

    private double runRpn(double[] vars) {
        double[] stack = new double[maxStackDepth];
        int sp = 0;
        for (int pc = 0, len = opcodes.length; pc < len; pc++) {
            sp = stepInstruction(opcodes[pc], operands[pc], stack, sp, vars, 0.0D);
        }
        return stack[0];
    }

    private int stepInstruction(
            byte op, int operand, double[] stack, int sp,
            double @org.jspecify.annotations.Nullable [] vars, double singleValue
    ) {
        return switch (op) {
            case FormulaOps.OP_CONST -> {
                stack[sp] = constants[operand];
                yield sp + 1;
            }
            case FormulaOps.OP_VAR -> {
                stack[sp] = vars != null ? vars[operand] : singleValue;
                yield sp + 1;
            }
            case FormulaOps.OP_UNARY -> {
                stack[sp - 1] = FormulaOps.UNARY_TABLE.get(operand).apply(stack[sp - 1]);
                yield sp;
            }
            case FormulaOps.OP_BINARY -> {
                stack[sp - 2] = FormulaOps.BINARY_TABLE.get(operand).apply(stack[sp - 2], stack[sp - 1]);
                yield sp - 1;
            }
            case FormulaOps.OP_TERNARY -> {
                stack[sp - 3] = FormulaOps.TERNARY_TABLE.get(operand)
                        .apply(stack[sp - 3], stack[sp - 2], stack[sp - 1]);
                yield sp - 2;
            }
            default -> throw new IllegalStateException("Unknown formula opcode: " + op);
        };
    }

    @Override
    public String toString() {
        return "CompiledFormula[" + expression + "]";
    }
}
