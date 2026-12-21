package com.aether.core.math;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure Java 25, zero-reflection compiled mathematical formula engine for pricing curves,
 * upgrade costs, island level scaling, and combat damage formulas.
 * <p>
 * Supports {@code + - * / % ^}, unary {@code +/-}, parentheses, constants ({@code pi}, {@code e}),
 * arbitrary named variables, and built-in functions ({@code abs}, {@code floor}, {@code ceil},
 * {@code round}, {@code sqrt}, {@code ln}, {@code log10}, {@code log}, {@code sin}, {@code cos},
 * {@code exp}, {@code min}, {@code max}, {@code pow}, {@code clamp}).
 */
public final class FormulaEngine {

    private FormulaEngine() {}

    /** Compiles an expression, discovering variables in encounter order. */
    public static CompiledFormula compile(String expression) {
        Objects.requireNonNull(expression, "expression");
        return new FormulaCompiler(expression, List.of()).compile();
    }

    /**
     * Compiles an expression with a fixed leading variable order so callers can evaluate with
     * zero-allocation indexed {@code double...} arguments regardless of expression variable order.
     */
    public static CompiledFormula compile(String expression, List<String> fixedVariableOrder) {
        Objects.requireNonNull(expression, "expression");
        Objects.requireNonNull(fixedVariableOrder, "fixedVariableOrder");
        return new FormulaCompiler(expression, fixedVariableOrder).compile();
    }

    /** Convenience one-shot evaluation for constant expressions (compile once for hot paths). */
    public static double evaluate(String expression) {
        return compile(expression).evaluateSingle(0.0D);
    }

    /** Convenience one-shot evaluation with named variables (compile once for hot paths). */
    public static double evaluate(String expression, Map<String, Double> variables) {
        return compile(expression).evaluate(variables);
    }
}
