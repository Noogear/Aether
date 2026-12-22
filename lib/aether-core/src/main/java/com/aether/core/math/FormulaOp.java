package com.aether.core.math;

/**
 * Package-private binary operators for {@link FormulaEngine} covering arithmetic,
 * IEEE-754 comparisons, and short-circuit boolean logic.
 */
enum FormulaOp {

    ADD(true, false, false),
    SUB(true, false, false),
    MUL(true, false, false),
    DIV(true, false, false),
    MOD(true, false, false),
    POW(true, false, false),

    EQ(false, true, false),
    NEQ(false, true, false),
    GT(false, true, false),
    LT(false, true, false),
    GTE(false, true, false),
    LTE(false, true, false),

    AND(false, false, true),
    OR(false, false, true);

    private final boolean arithmetic;
    private final boolean comparison;
    private final boolean logical;

    FormulaOp(boolean arithmetic, boolean comparison, boolean logical) {
        this.arithmetic = arithmetic;
        this.comparison = comparison;
        this.logical = logical;
    }

    boolean isArithmetic() {
        return arithmetic;
    }

    boolean isComparison() {
        return comparison;
    }

    boolean isLogical() {
        return logical;
    }

    double apply(double l, double r, boolean safeMath) {
        if (arithmetic) {
            return applyArithmetic(l, r, safeMath);
        }
        if (comparison) {
            return applyComparison(l, r);
        }
        return this == AND
                ? (FormulaMath.isTruthy(l) && FormulaMath.isTruthy(r) ? 1.0D : 0.0D)
                : (FormulaMath.isTruthy(l) || FormulaMath.isTruthy(r) ? 1.0D : 0.0D);
    }

    private double applyArithmetic(double l, double r, boolean safeMath) {
        return switch (this) {
            case ADD -> l + r;
            case SUB -> l - r;
            case MUL -> l * r;
            case DIV -> safeMath ? FormulaMath.safeDiv(l, r) : l / r;
            case MOD -> safeMath ? FormulaMath.safeMod(l, r) : l % r;
            case POW -> Math.pow(l, r);
            default -> throw new IllegalStateException("Non-arithmetic op: " + this);
        };
    }

    private double applyComparison(double l, double r) {
        boolean matched = switch (this) {
            case EQ -> l == r;
            case NEQ -> l != r;
            case GT -> l > r;
            case LT -> l < r;
            case GTE -> l >= r;
            case LTE -> l <= r;
            default -> throw new IllegalStateException("Non-comparison op: " + this);
        };
        return matched ? 1.0D : 0.0D;
    }
}
