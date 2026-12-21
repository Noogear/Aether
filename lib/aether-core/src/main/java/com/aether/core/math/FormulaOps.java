package com.aether.core.math;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleUnaryOperator;

/**
 * Package-private operator, constant, and built-in function tables for {@link FormulaEngine}.
 * Backed by immutable enums and {@link Map#ofEntries} for O(1) lookup with zero reflection.
 */
final class FormulaOps {

    static final byte OP_CONST = 1;
    static final byte OP_VAR = 2;
    static final byte OP_UNARY = 3;
    static final byte OP_BINARY = 4;
    static final byte OP_TERNARY = 5;

    enum UnaryOp {
        NEG(v -> -v),
        ABS(Math::abs),
        FLOOR(Math::floor),
        CEIL(Math::ceil),
        ROUND(v -> Double.isFinite(v) ? Math.floor(v + 0.5D) : v),
        SQRT(Math::sqrt),
        LN(Math::log),
        LOG10(Math::log10),
        SIN(Math::sin),
        COS(Math::cos),
        EXP(Math::exp);

        private final DoubleUnaryOperator fn;

        UnaryOp(DoubleUnaryOperator fn) {
            this.fn = fn;
        }

        double apply(double a) {
            return fn.applyAsDouble(a);
        }
    }

    enum BinaryOp {
        ADD(Double::sum),
        SUB((a, b) -> a - b),
        MUL((a, b) -> a * b),
        DIV((a, b) -> a / b),
        MOD((a, b) -> a % b),
        POW(Math::pow),
        MIN(Math::min),
        MAX(Math::max),
        LOG((base, value) -> Math.log(value) / Math.log(base));

        private final DoubleBinaryOperator fn;

        BinaryOp(DoubleBinaryOperator fn) {
            this.fn = fn;
        }

        double apply(double a, double b) {
            return fn.applyAsDouble(a, b);
        }
    }

    enum TernaryOp {
        CLAMP;

        double apply(double value, double min, double max) {
            return Math.max(min, Math.min(max, value));
        }
    }

    record FnSpec(byte opcode, int opOrdinal, int arity) {}

    static final List<UnaryOp> UNARY_TABLE = List.of(UnaryOp.values());
    static final List<BinaryOp> BINARY_TABLE = List.of(BinaryOp.values());
    static final List<TernaryOp> TERNARY_TABLE = List.of(TernaryOp.values());

    private static final Map<String, Double> CONSTANTS = Map.of(
            "pi", Math.PI,
            "e", Math.E
    );

    private static final Map<String, FnSpec> FUNCTIONS = Map.ofEntries(
            Map.entry("abs", new FnSpec(OP_UNARY, UnaryOp.ABS.ordinal(), 1)),
            Map.entry("floor", new FnSpec(OP_UNARY, UnaryOp.FLOOR.ordinal(), 1)),
            Map.entry("ceil", new FnSpec(OP_UNARY, UnaryOp.CEIL.ordinal(), 1)),
            Map.entry("round", new FnSpec(OP_UNARY, UnaryOp.ROUND.ordinal(), 1)),
            Map.entry("sqrt", new FnSpec(OP_UNARY, UnaryOp.SQRT.ordinal(), 1)),
            Map.entry("ln", new FnSpec(OP_UNARY, UnaryOp.LN.ordinal(), 1)),
            Map.entry("log10", new FnSpec(OP_UNARY, UnaryOp.LOG10.ordinal(), 1)),
            Map.entry("sin", new FnSpec(OP_UNARY, UnaryOp.SIN.ordinal(), 1)),
            Map.entry("cos", new FnSpec(OP_UNARY, UnaryOp.COS.ordinal(), 1)),
            Map.entry("exp", new FnSpec(OP_UNARY, UnaryOp.EXP.ordinal(), 1)),
            Map.entry("min", new FnSpec(OP_BINARY, BinaryOp.MIN.ordinal(), 2)),
            Map.entry("max", new FnSpec(OP_BINARY, BinaryOp.MAX.ordinal(), 2)),
            Map.entry("pow", new FnSpec(OP_BINARY, BinaryOp.POW.ordinal(), 2)),
            Map.entry("log", new FnSpec(OP_BINARY, BinaryOp.LOG.ordinal(), 2)),
            Map.entry("clamp", new FnSpec(OP_TERNARY, TernaryOp.CLAMP.ordinal(), 3))
    );

    private FormulaOps() {}

    static @Nullable Double lookupConstant(String lowerName) {
        return CONSTANTS.get(lowerName);
    }

    static @Nullable FnSpec lookupFunction(String lowerName) {
        return FUNCTIONS.get(lowerName);
    }
}
