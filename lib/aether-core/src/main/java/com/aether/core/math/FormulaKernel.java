package com.aether.core.math;

import java.util.function.IntToDoubleFunction;

/**
 * Package-private tiered execution kernels backing {@link CompiledFormula}.
 * Constant and affine forms execute directly via {@link Math#fma} without hidden-class generation;
 * nonlinear forms extend {@link JitArity0}..{@link JitArityN}.
 */
sealed interface FormulaKernel permits
        FormulaKernel.ConstKernel,
        FormulaKernel.DirectVarKernel,
        FormulaKernel.Affine1Kernel,
        FormulaKernel.ClampAffine1Kernel,
        FormulaKernel.Affine2Kernel,
        FormulaKernel.JitBase {

    CompiledFormula.Tier tier();

    default double eval0() {
        throw new UnsupportedOperationException("Formula requires input variables");
    }

    default double eval1(double v0) {
        return eval0();
    }

    default double eval2(double v0, double v1) {
        return eval1(v0);
    }

    default double eval3(double v0, double v1, double v2) {
        return eval2(v0, v1);
    }

    default double eval4(double v0, double v1, double v2, double v3) {
        return eval3(v0, v1, v2);
    }

    default double eval5(double v0, double v1, double v2, double v3, double v4) {
        return eval4(v0, v1, v2, v3);
    }

    default double eval6(double v0, double v1, double v2, double v3, double v4, double v5) {
        return eval5(v0, v1, v2, v3, v4);
    }

    double evalArray(double[] vars);

    double evalLazy(IntToDoubleFunction reader);

    static double pickScalar(int index, double v0, double v1, double v2, double v3, double v4, double v5) {
        return switch (index) {
            case 0 -> v0;
            case 1 -> v1;
            case 2 -> v2;
            case 3 -> v3;
            case 4 -> v4;
            default -> v5;
        };
    }

    record ConstKernel(double value) implements FormulaKernel {
        @Override public CompiledFormula.Tier tier() { return CompiledFormula.Tier.CONSTANT; }
        @Override public double eval0() { return value; }
        @Override public double eval1(double v0) { return value; }
        @Override public double eval2(double v0, double v1) { return value; }
        @Override public double eval3(double v0, double v1, double v2) { return value; }
        @Override public double eval4(double v0, double v1, double v2, double v3) { return value; }
        @Override public double eval5(double v0, double v1, double v2, double v3, double v4) { return value; }
        @Override public double eval6(double v0, double v1, double v2, double v3, double v4, double v5) { return value; }
        @Override public double evalArray(double[] vars) { return value; }
        @Override public double evalLazy(IntToDoubleFunction reader) { return value; }
    }

    record DirectVarKernel(int varIndex) implements FormulaKernel {
        @Override public CompiledFormula.Tier tier() { return CompiledFormula.Tier.DIRECT_VAR; }
        @Override public double eval1(double v0) { return v0; }
        @Override public double eval2(double v0, double v1) { return varIndex == 0 ? v0 : v1; }
        @Override public double eval3(double v0, double v1, double v2) { return pickScalar(varIndex, v0, v1, v2, 0.0D, 0.0D, 0.0D); }
        @Override public double eval4(double v0, double v1, double v2, double v3) { return pickScalar(varIndex, v0, v1, v2, v3, 0.0D, 0.0D); }
        @Override public double eval5(double v0, double v1, double v2, double v3, double v4) { return pickScalar(varIndex, v0, v1, v2, v3, v4, 0.0D); }
        @Override public double eval6(double v0, double v1, double v2, double v3, double v4, double v5) { return pickScalar(varIndex, v0, v1, v2, v3, v4, v5); }
        @Override public double evalArray(double[] vars) { return vars[varIndex]; }
        @Override public double evalLazy(IntToDoubleFunction reader) { return reader.applyAsDouble(varIndex); }
    }

    record Affine1Kernel(int varIndex, double scale, double offset) implements FormulaKernel {
        @Override public CompiledFormula.Tier tier() { return CompiledFormula.Tier.AFFINE; }
        @Override public double eval1(double v0) { return Math.fma(scale, v0, offset); }
        @Override public double eval2(double v0, double v1) { return Math.fma(scale, varIndex == 0 ? v0 : v1, offset); }
        @Override public double eval3(double v0, double v1, double v2) { return Math.fma(scale, pickScalar(varIndex, v0, v1, v2, 0.0D, 0.0D, 0.0D), offset); }
        @Override public double eval4(double v0, double v1, double v2, double v3) { return Math.fma(scale, pickScalar(varIndex, v0, v1, v2, v3, 0.0D, 0.0D), offset); }
        @Override public double eval5(double v0, double v1, double v2, double v3, double v4) { return Math.fma(scale, pickScalar(varIndex, v0, v1, v2, v3, v4, 0.0D), offset); }
        @Override public double eval6(double v0, double v1, double v2, double v3, double v4, double v5) { return Math.fma(scale, pickScalar(varIndex, v0, v1, v2, v3, v4, v5), offset); }
        @Override public double evalArray(double[] vars) { return Math.fma(scale, vars[varIndex], offset); }
        @Override public double evalLazy(IntToDoubleFunction reader) { return Math.fma(scale, reader.applyAsDouble(varIndex), offset); }
    }

    record ClampAffine1Kernel(int varIndex, double scale, double offset, double min, double max) implements FormulaKernel {
        @Override public CompiledFormula.Tier tier() { return CompiledFormula.Tier.AFFINE; }
        private double apply(double x) { return FormulaMath.clamp(Math.fma(scale, x, offset), min, max); }
        @Override public double eval1(double v0) { return apply(v0); }
        @Override public double eval2(double v0, double v1) { return apply(varIndex == 0 ? v0 : v1); }
        @Override public double eval3(double v0, double v1, double v2) { return apply(pickScalar(varIndex, v0, v1, v2, 0.0D, 0.0D, 0.0D)); }
        @Override public double eval4(double v0, double v1, double v2, double v3) { return apply(pickScalar(varIndex, v0, v1, v2, v3, 0.0D, 0.0D)); }
        @Override public double eval5(double v0, double v1, double v2, double v3, double v4) { return apply(pickScalar(varIndex, v0, v1, v2, v3, v4, 0.0D)); }
        @Override public double eval6(double v0, double v1, double v2, double v3, double v4, double v5) { return apply(pickScalar(varIndex, v0, v1, v2, v3, v4, v5)); }
        @Override public double evalArray(double[] vars) { return apply(vars[varIndex]); }
        @Override public double evalLazy(IntToDoubleFunction reader) { return apply(reader.applyAsDouble(varIndex)); }
    }

    record Affine2Kernel(int xIndex, double scaleX, int yIndex, double scaleY, double offset) implements FormulaKernel {
        @Override public CompiledFormula.Tier tier() { return CompiledFormula.Tier.AFFINE; }
        private double apply(double x, double y) { return Math.fma(scaleX, x, Math.fma(scaleY, y, offset)); }
        @Override public double eval2(double v0, double v1) { return apply(xIndex == 0 ? v0 : v1, yIndex == 0 ? v0 : v1); }
        @Override public double eval3(double v0, double v1, double v2) {
            return apply(pickScalar(xIndex, v0, v1, v2, 0.0D, 0.0D, 0.0D), pickScalar(yIndex, v0, v1, v2, 0.0D, 0.0D, 0.0D));
        }
        @Override public double eval4(double v0, double v1, double v2, double v3) {
            return apply(pickScalar(xIndex, v0, v1, v2, v3, 0.0D, 0.0D), pickScalar(yIndex, v0, v1, v2, v3, 0.0D, 0.0D));
        }
        @Override public double eval5(double v0, double v1, double v2, double v3, double v4) {
            return apply(pickScalar(xIndex, v0, v1, v2, v3, v4, 0.0D), pickScalar(yIndex, v0, v1, v2, v3, v4, 0.0D));
        }
        @Override public double eval6(double v0, double v1, double v2, double v3, double v4, double v5) {
            return apply(pickScalar(xIndex, v0, v1, v2, v3, v4, v5), pickScalar(yIndex, v0, v1, v2, v3, v4, v5));
        }
        @Override public double evalArray(double[] vars) { return apply(vars[xIndex], vars[yIndex]); }
        @Override public double evalLazy(IntToDoubleFunction reader) {
            return apply(reader.applyAsDouble(xIndex), reader.applyAsDouble(yIndex));
        }
    }

    abstract non-sealed class JitBase implements FormulaKernel {
        @Override public final CompiledFormula.Tier tier() { return CompiledFormula.Tier.COMPILED; }
    }

    abstract class JitArity0 extends JitBase {
        @Override public double evalArray(double[] vars) { return eval0(); }
        @Override public double evalLazy(IntToDoubleFunction reader) { return eval0(); }
    }

    abstract class JitArity1 extends JitBase {
        @Override public double evalArray(double[] vars) { return eval1(vars[0]); }
    }

    abstract class JitArity2 extends JitBase {
        @Override public double evalArray(double[] vars) { return eval2(vars[0], vars[1]); }
    }

    abstract class JitArity3 extends JitBase {
        @Override public double evalArray(double[] vars) { return eval3(vars[0], vars[1], vars[2]); }
    }

    abstract class JitArity4 extends JitBase {
        @Override public double evalArray(double[] vars) { return eval4(vars[0], vars[1], vars[2], vars[3]); }
    }

    abstract class JitArity5 extends JitBase {
        @Override public double evalArray(double[] vars) { return eval5(vars[0], vars[1], vars[2], vars[3], vars[4]); }
    }

    abstract class JitArity6 extends JitBase {
        @Override public double evalArray(double[] vars) { return eval6(vars[0], vars[1], vars[2], vars[3], vars[4], vars[5]); }
    }

    abstract class JitArityN extends JitBase {}
}
