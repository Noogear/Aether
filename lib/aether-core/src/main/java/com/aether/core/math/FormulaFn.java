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

    ABS(1, 1, 2, true, "abs", Owner.MATH),
    ROUND(1, 1, 2, true, "roundHalfUp", Owner.RUNTIME),
    CEIL(1, 1, 2, true, "ceil", Owner.MATH),
    FLOOR(1, 1, 2, true, "floor", Owner.MATH),
    SQRT(1, 1, 6, true, "sqrt", Owner.MATH),
    CBRT(1, 1, 8, true, "cbrt", Owner.MATH),
    SIN(1, 1, 12, true, "sin", Owner.MATH),
    COS(1, 1, 12, true, "cos", Owner.MATH),
    FSIN(1, 1, 3, true, "sin", Owner.FAST_TRIG),
    FCOS(1, 1, 3, true, "cos", Owner.FAST_TRIG),
    TAN(1, 1, 12, true, "tan", Owner.MATH),
    ASIN(1, 1, 12, true, "asin", Owner.MATH),
    ACOS(1, 1, 12, true, "acos", Owner.MATH),
    ATAN(1, 1, 12, true, "atan", Owner.MATH),
    SINH(1, 1, 12, true, "sinh", Owner.MATH),
    COSH(1, 1, 12, true, "cosh", Owner.MATH),
    TANH(1, 1, 12, true, "tanh", Owner.MATH),
    LN(1, 1, 12, true, "log", Owner.MATH),
    LOG10(1, 1, 12, true, "log10", Owner.MATH),
    LOG2(1, 1, 12, true, "log2", Owner.RUNTIME),
    LOG(1, 2, 12, true, "logBase", Owner.RUNTIME),
    EXP(1, 1, 12, true, "exp", Owner.MATH),
    SIGN(1, 1, 2, true, "signum", Owner.MATH),
    SATURATE(1, 1, 2, true, "saturate", Owner.RUNTIME),
    POW(2, 2, 12, true, "pow", Owner.MATH),
    MIN(2, 2, 2, true, "min", Owner.MATH),
    MAX(2, 2, 2, true, "max", Owner.MATH),
    STEP(2, 2, 2, true, "step", Owner.RUNTIME),
    CLAMP(3, 3, 3, true, "clamp", Owner.RUNTIME),
    LERP(3, 3, 2, true, "lerp", Owner.RUNTIME),
    SMOOTHSTEP(1, 3, 6, true, "smoothstep", Owner.RUNTIME),
    MAP(5, 5, 5, true, "map", Owner.RUNTIME),
    RAND(0, 2, 8, false, "rand0", Owner.RUNTIME);

    private enum Owner {
        MATH(ClassDesc.of(Math.class.getName())),
        RUNTIME(ClassDesc.of(FormulaMath.class.getName())),
        FAST_TRIG(ClassDesc.of(FastTrig.class.getName()));

        final ClassDesc desc;

        Owner(ClassDesc desc) {
            this.desc = desc;
        }
    }

    static final ClassDesc CD_MATH = Owner.MATH.desc;
    static final ClassDesc CD_RUNTIME = Owner.RUNTIME.desc;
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
    private final Owner owner;

    FormulaFn(int minArity, int maxArity, int cost, boolean foldable, String targetMethod, Owner owner) {
        this.minArity = minArity;
        this.maxArity = maxArity;
        this.cost = cost;
        this.foldable = foldable;
        this.targetMethod = targetMethod;
        this.owner = owner;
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
            case FSIN -> FastTrig.sin(a);
            case FCOS -> FastTrig.cos(a);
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
        cb.invokestatic(owner.desc, targetMethod, descriptorFor(argCount));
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
