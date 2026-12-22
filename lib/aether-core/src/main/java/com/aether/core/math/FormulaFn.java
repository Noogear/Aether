package com.aether.core.math;

import org.jspecify.annotations.Nullable;

import java.lang.classfile.CodeBuilder;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import static java.lang.constant.ConstantDescs.CD_double;

/**
 * Built-in mathematical functions supporting compile-time evaluation and direct JVM bytecode emission.
 */
enum FormulaFn {

    ABS(1, 1, 2, true, "abs", true),
    ROUND(1, 1, 2, true, "roundHalfUp", false),
    CEIL(1, 1, 2, true, "ceil", true),
    FLOOR(1, 1, 2, true, "floor", true),
    SQRT(1, 1, 6, true, "sqrt", true),
    CBRT(1, 1, 8, true, "cbrt", true),
    SIN(1, 1, 12, true, "sin", true),
    COS(1, 1, 12, true, "cos", true),
    TAN(1, 1, 12, true, "tan", true),
    ASIN(1, 1, 12, true, "asin", true),
    ACOS(1, 1, 12, true, "acos", true),
    ATAN(1, 1, 12, true, "atan", true),
    SINH(1, 1, 12, true, "sinh", true),
    COSH(1, 1, 12, true, "cosh", true),
    TANH(1, 1, 12, true, "tanh", true),
    LN(1, 1, 12, true, "log", true),
    LOG10(1, 1, 12, true, "log10", true),
    LOG2(1, 1, 12, true, "log2", false),
    LOG(1, 2, 12, true, "logBase", false),
    EXP(1, 1, 12, true, "exp", true),
    SIGN(1, 1, 2, true, "signum", true),
    SATURATE(1, 1, 2, true, "saturate", false),
    POW(2, 2, 12, true, "pow", true),
    MIN(2, 2, 2, true, "min", true),
    MAX(2, 2, 2, true, "max", true),
    STEP(2, 2, 2, true, "step", false),
    CLAMP(3, 3, 3, true, "clamp", false),
    LERP(3, 3, 2, true, "lerp", false),
    SMOOTHSTEP(1, 3, 6, true, "smoothstep", false),
    MAP(5, 5, 5, true, "map", false),
    RAND(0, 2, 8, false, "rand0", false);

    static final ClassDesc CD_MATH = ClassDesc.of(Math.class.getName());
    static final ClassDesc CD_RUNTIME = ClassDesc.of(FormulaMath.class.getName());
    private static final MethodTypeDesc MTD_D0 = MethodTypeDesc.of(CD_double);
    private static final MethodTypeDesc MTD_D1 = MethodTypeDesc.of(CD_double, CD_double);
    private static final MethodTypeDesc MTD_D2 = MethodTypeDesc.of(CD_double, CD_double, CD_double);
    private static final MethodTypeDesc MTD_D3 = MethodTypeDesc.of(CD_double, CD_double, CD_double, CD_double);
    private static final MethodTypeDesc MTD_D5 = MethodTypeDesc.of(
            CD_double, CD_double, CD_double, CD_double, CD_double, CD_double
    );

    private static final Map<String, FormulaFn> BY_NAME = buildLookup();

    private final int minArity;
    private final int maxArity;
    private final int cost;
    private final boolean foldable;
    private final String targetMethod;
    private final boolean javaMath;

    FormulaFn(int minArity, int maxArity, int cost, boolean foldable, String targetMethod, boolean javaMath) {
        this.minArity = minArity;
        this.maxArity = maxArity;
        this.cost = cost;
        this.foldable = foldable;
        this.targetMethod = targetMethod;
        this.javaMath = javaMath;
    }

    private static Map<String, FormulaFn> buildLookup() {
        Map<String, FormulaFn> map = new HashMap<>(values().length * 2);
        for (FormulaFn fn : values()) {
            map.put(fn.name().toLowerCase(Locale.ROOT), fn);
        }
        map.put("signum", SIGN);
        return Map.copyOf(map);
    }

    static @Nullable FormulaFn lookup(String lowerName) {
        return BY_NAME.get(lowerName);
    }

    int cost() {
        return cost;
    }

    boolean isFoldable() {
        return foldable;
    }

    boolean acceptsArity(int count) {
        if (this == SMOOTHSTEP) {
            return count == 1 || count == 3;
        }
        return count >= minArity && count <= maxArity;
    }

    String expectedArityText() {
        if (this == SMOOTHSTEP) {
            return "1 or 3";
        }
        return minArity == maxArity ? Integer.toString(minArity) : minArity + ".." + maxArity;
    }

    double apply(double[] args, boolean safeMath) {
        if (args.length == 1) {
            return applyUnary(args[0], safeMath);
        }
        return applyMulti(args, safeMath);
    }

    private double applyUnary(double a, boolean safeMath) {
        return switch (this) {
            case ABS -> Math.abs(a);
            case ROUND -> FormulaMath.roundHalfUp(a);
            case CEIL -> Math.ceil(a);
            case FLOOR -> Math.floor(a);
            case SQRT -> safeMath ? FormulaMath.safeSqrt(a) : Math.sqrt(a);
            case CBRT -> Math.cbrt(a);
            case SIN -> Math.sin(a);
            case COS -> Math.cos(a);
            case TAN -> Math.tan(a);
            case ASIN -> Math.asin(a);
            case ACOS -> Math.acos(a);
            case ATAN -> Math.atan(a);
            case SINH -> Math.sinh(a);
            case COSH -> Math.cosh(a);
            case TANH -> Math.tanh(a);
            case LN -> Math.log(a);
            case LOG10, LOG -> Math.log10(a);
            case LOG2 -> FormulaMath.log2(a);
            case EXP -> Math.exp(a);
            case SIGN -> Math.signum(a);
            case SATURATE -> FormulaMath.saturate(a);
            case SMOOTHSTEP -> FormulaMath.smoothstep(a);
            case RAND -> FormulaMath.rand1(a);
            default -> throw new IllegalStateException("Unsupported unary function: " + this);
        };
    }

    private double applyMulti(double[] a, boolean safeMath) {
        return switch (this) {
            case POW -> Math.pow(a[0], a[1]);
            case MIN -> Math.min(a[0], a[1]);
            case MAX -> Math.max(a[0], a[1]);
            case STEP -> FormulaMath.step(a[0], a[1]);
            case LOG -> safeMath ? FormulaMath.safeLogBase(a[0], a[1]) : FormulaMath.logBase(a[0], a[1]);
            case CLAMP -> FormulaMath.clamp(a[0], a[1], a[2]);
            case LERP -> FormulaMath.lerp(a[0], a[1], a[2]);
            case SMOOTHSTEP -> FormulaMath.smoothstep(a[0], a[1], a[2]);
            case MAP -> safeMath
                    ? FormulaMath.safeMap(a[0], a[1], a[2], a[3], a[4])
                    : FormulaMath.map(a[0], a[1], a[2], a[3], a[4]);
            case RAND -> a.length == 0 ? FormulaMath.rand0() : FormulaMath.rand2(a[0], a[1]);
            default -> throw new IllegalStateException("Unsupported multi-arg function: " + this);
        };
    }

    void emit(CodeBuilder cb, int argCount, boolean safeMath) {
        if (this == SQRT && safeMath) {
            cb.invokestatic(CD_RUNTIME, "safeSqrt", MTD_D1);
            return;
        }
        if (this == LOG) {
            if (argCount == 1) {
                cb.invokestatic(CD_MATH, "log10", MTD_D1);
            } else {
                cb.invokestatic(CD_RUNTIME, safeMath ? "safeLogBase" : "logBase", MTD_D2);
            }
            return;
        }
        if (this == MAP) {
            cb.invokestatic(CD_RUNTIME, safeMath ? "safeMap" : "map", MTD_D5);
            return;
        }
        if (this == RAND) {
            emitRand(cb, argCount);
            return;
        }
        ClassDesc owner = javaMath ? CD_MATH : CD_RUNTIME;
        cb.invokestatic(owner, targetMethod, descriptorFor(argCount));
    }

    private static void emitRand(CodeBuilder cb, int argCount) {
        if (argCount == 0) {
            cb.invokestatic(CD_RUNTIME, "rand0", MTD_D0);
        } else if (argCount == 1) {
            cb.invokestatic(CD_RUNTIME, "rand1", MTD_D1);
        } else {
            cb.invokestatic(CD_RUNTIME, "rand2", MTD_D2);
        }
    }

    private static MethodTypeDesc descriptorFor(int argCount) {
        return switch (argCount) {
            case 0 -> MTD_D0;
            case 1 -> MTD_D1;
            case 2 -> MTD_D2;
            case 3 -> MTD_D3;
            case 5 -> MTD_D5;
            default -> throw new IllegalStateException("Unsupported function arity: " + argCount);
        };
    }
}
