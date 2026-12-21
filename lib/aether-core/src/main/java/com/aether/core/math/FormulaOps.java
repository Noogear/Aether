package com.aether.core.math;

import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * Package-private flat RPN opcodes, compile-time constants, and branch-friendly evaluators for {@link FormulaEngine}.
 * Eliminates functional-interface indirection and megamorphic dispatch in {@link CompiledFormula}.
 */
final class FormulaOps {

    static final byte OP_CONST = 0;
    static final byte OP_VAR = 1;

    static final byte OP_UNARY_START = 2;
    static final byte OP_NEG = 2;
    static final byte OP_ABS = 3;
    static final byte OP_FLOOR = 4;
    static final byte OP_CEIL = 5;
    static final byte OP_ROUND = 6;
    static final byte OP_SQRT = 7;
    static final byte OP_LN = 8;
    static final byte OP_LOG10 = 9;
    static final byte OP_SIN = 10;
    static final byte OP_COS = 11;
    static final byte OP_EXP = 12;

    static final byte OP_BINARY_START = 13;
    static final byte OP_ADD = 13;
    static final byte OP_SUB = 14;
    static final byte OP_MUL = 15;
    static final byte OP_DIV = 16;
    static final byte OP_MOD = 17;
    static final byte OP_POW = 18;
    static final byte OP_MIN = 19;
    static final byte OP_MAX = 20;
    static final byte OP_LOG = 21;

    static final byte OP_CLAMP = 22;

    record FnSpec(byte opcode, int arity) {}

    private static final Map<String, Double> CONSTANTS = Map.of(
            "pi", Math.PI,
            "e", Math.E
    );

    private static final Map<String, FnSpec> FUNCTIONS = Map.ofEntries(
            Map.entry("abs", new FnSpec(OP_ABS, 1)),
            Map.entry("floor", new FnSpec(OP_FLOOR, 1)),
            Map.entry("ceil", new FnSpec(OP_CEIL, 1)),
            Map.entry("round", new FnSpec(OP_ROUND, 1)),
            Map.entry("sqrt", new FnSpec(OP_SQRT, 1)),
            Map.entry("ln", new FnSpec(OP_LN, 1)),
            Map.entry("log10", new FnSpec(OP_LOG10, 1)),
            Map.entry("sin", new FnSpec(OP_SIN, 1)),
            Map.entry("cos", new FnSpec(OP_COS, 1)),
            Map.entry("exp", new FnSpec(OP_EXP, 1)),
            Map.entry("min", new FnSpec(OP_MIN, 2)),
            Map.entry("max", new FnSpec(OP_MAX, 2)),
            Map.entry("pow", new FnSpec(OP_POW, 2)),
            Map.entry("log", new FnSpec(OP_LOG, 2)),
            Map.entry("clamp", new FnSpec(OP_CLAMP, 3))
    );

    private FormulaOps() {}

    static @Nullable Double lookupConstant(String lowerName) { return CONSTANTS.get(lowerName); }
    static @Nullable FnSpec lookupFunction(String lowerName) { return FUNCTIONS.get(lowerName); }

    static double applyUnary(byte op, double a) {
        return op <= OP_ROUND ? applyRoundingUnary(op, a) : applyTranscendentalUnary(op, a);
    }

    private static double applyRoundingUnary(byte op, double a) {
        return switch (op) {
            case OP_NEG -> -a;
            case OP_ABS -> Math.abs(a);
            case OP_FLOOR -> Math.floor(a);
            case OP_CEIL -> Math.ceil(a);
            case OP_ROUND -> Double.isFinite(a) ? Math.floor(a + 0.5D) : a;
            default -> throw new IllegalStateException("Unknown unary opcode: " + op);
        };
    }

    private static double applyTranscendentalUnary(byte op, double a) {
        return switch (op) {
            case OP_SQRT -> Math.sqrt(a);
            case OP_LN -> Math.log(a);
            case OP_LOG10 -> Math.log10(a);
            case OP_SIN -> Math.sin(a);
            case OP_COS -> Math.cos(a);
            case OP_EXP -> Math.exp(a);
            default -> throw new IllegalStateException("Unknown unary opcode: " + op);
        };
    }

    static double applyBinary(byte op, double a, double b) {
        return switch (op) {
            case OP_ADD -> a + b;
            case OP_SUB -> a - b;
            case OP_MUL -> a * b;
            case OP_DIV -> a / b;
            case OP_MOD -> a % b;
            case OP_POW -> Math.pow(a, b);
            case OP_MIN -> Math.min(a, b);
            case OP_MAX -> Math.max(a, b);
            case OP_LOG -> Math.log(b) / Math.log(a);
            default -> throw new IllegalStateException("Unknown binary opcode: " + op);
        };
    }

    static double applyClamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    static int stackDelta(byte op) {
        if (op <= OP_VAR) return 1;
        if (op < OP_BINARY_START) return 0;
        return op < OP_CLAMP ? -1 : -2;
    }
}
