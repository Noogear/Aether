package com.aether.core.math;

import com.aether.core.math.FormulaNode.Binary;
import com.aether.core.math.FormulaNode.Call;
import com.aether.core.math.FormulaNode.Lit;
import com.aether.core.math.FormulaNode.Ternary;
import com.aether.core.math.FormulaNode.Unary;
import com.aether.core.math.FormulaNode.UnaryOp;
import com.aether.core.math.FormulaNode.Var;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import org.jspecify.annotations.Nullable;

import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntToDoubleFunction;

import static java.lang.constant.ConstantDescs.CD_double;
import static java.lang.constant.ConstantDescs.CD_void;
import static java.lang.constant.ConstantDescs.INIT_NAME;
import static java.lang.constant.ConstantDescs.MTD_void;

/**
 * Package-private tiered compiler specializing constants and affine formulas via {@link Math#fma}
 * and compiling nonlinear shapes into cached JDK 25 {@link ClassFile} hidden classes with
 * lifted instance constant fields.
 */
final class FormulaBytecodeCompiler {

    private static final int SHAPE_CACHE_LIMIT = 4_096;
    private static final AtomicInteger CLASS_COUNTER = new AtomicInteger();
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    private static final String PACKAGE_INTERNAL = FormulaBytecodeCompiler.class.getPackageName().replace('.', '/');
    private static final ClassDesc CD_DOUBLE_ARRAY = CD_double.arrayType();
    private static final ClassDesc CD_INT_TO_DOUBLE = ClassDesc.of(IntToDoubleFunction.class.getName());
    private static final MethodTypeDesc MTD_EVAL_ARRAY = MethodTypeDesc.of(CD_double, CD_DOUBLE_ARRAY);
    private static final MethodTypeDesc MTD_EVAL_LAZY = MethodTypeDesc.of(CD_double, CD_INT_TO_DOUBLE);
    private static final MethodTypeDesc MTD_CTOR_ARRAY = MethodTypeDesc.of(CD_void, CD_DOUBLE_ARRAY);
    private static final ClassDesc[] ARITY_BASES = {
            ClassDesc.of(FormulaKernel.JitArity0.class.getName()),
            ClassDesc.of(FormulaKernel.JitArity1.class.getName()),
            ClassDesc.of(FormulaKernel.JitArity2.class.getName()),
            ClassDesc.of(FormulaKernel.JitArity3.class.getName()),
            ClassDesc.of(FormulaKernel.JitArity4.class.getName()),
            ClassDesc.of(FormulaKernel.JitArity5.class.getName()),
            ClassDesc.of(FormulaKernel.JitArity6.class.getName()),
            ClassDesc.of(FormulaKernel.JitArityN.class.getName())
    };

    private record ShapeFactory(@Nullable FormulaKernel singleton, @Nullable MethodHandle arrayCtor) {
        FormulaKernel create(double[] lifted) {
            if (singleton != null) {
                return singleton;
            }
            try {
                return (FormulaKernel) arrayCtor.invokeExact(lifted);
            } catch (Error err) {
                throw err;
            } catch (Throwable ex) {
                throw new IllegalStateException("Failed to instantiate compiled formula kernel", ex);
            }
        }
    }

    private static final Cache<String, ShapeFactory> SHAPE_CACHE = Caffeine.newBuilder()
            .maximumSize(SHAPE_CACHE_LIMIT)
            .build();

    private FormulaBytecodeCompiler() {}

    static int shapeCacheSize() {
        SHAPE_CACHE.cleanUp();
        return Math.toIntExact(SHAPE_CACHE.estimatedSize());
    }

    static void clearCache() {
        SHAPE_CACHE.invalidateAll();
    }

    static FormulaKernel compileKernel(FormulaNode canonical, boolean safeMath) {
        if (canonical instanceof Lit(double v)) {
            return new FormulaKernel.ConstKernel(v);
        }
        FormulaKernel specialized = trySpecializeLinear(canonical);
        if (specialized != null) {
            return specialized;
        }
        int maxIdx = FormulaNode.maxVarIndex(canonical);
        int arity = maxIdx < 0 ? 0 : (maxIdx < 6 ? maxIdx + 1 : 7);
        DoubleArrayList lifted = new DoubleArrayList(4);
        StringBuilder key = new StringBuilder(64);
        key.append(safeMath ? 'S' : 'F').append(arity).append('|');
        FormulaNode templated = liftConstants(canonical, lifted, key);
        int liftedCount = lifted.size();
        key.append('|').append(liftedCount);
        ShapeFactory factory = SHAPE_CACHE.get(
                key.toString(),
                _ -> defineShape(templated, arity, maxIdx + 1, liftedCount, safeMath)
        );
        return factory.create(liftedCount == 0 ? new double[0] : lifted.toDoubleArray());
    }

    private record Linear1(int index, double scale, double offset) {}

    private static @Nullable FormulaKernel trySpecializeLinear(FormulaNode node) {
        Linear1 l1 = matchLinear1(node);
        if (l1 != null) {
            return (l1.scale() == 1.0D && l1.offset() == 0.0D)
                    ? new FormulaKernel.DirectVarKernel(l1.index())
                    : new FormulaKernel.Affine1Kernel(l1.index(), l1.scale(), l1.offset());
        }
        FormulaKernel clamp = matchClampedLinear1(node);
        return clamp != null ? clamp : matchAffine2(node);
    }

    private static @Nullable FormulaKernel matchClampedLinear1(FormulaNode node) {
        if (!(node instanceof Call(FormulaFn fn, List<FormulaNode> args))) {
            return null;
        }
        if (fn == FormulaFn.CLAMP && args.size() == 3
                && args.get(1) instanceof Lit(double lo) && args.get(2) instanceof Lit(double hi)) {
            return wrapClamp(args.get(0), lo, hi);
        }
        if (args.size() != 2 || !(args.get(1) instanceof Lit(double bound))) {
            return null;
        }
        if (fn == FormulaFn.MAX) {
            return wrapClamp(args.get(0), bound, Double.POSITIVE_INFINITY);
        }
        return fn == FormulaFn.MIN ? wrapClamp(args.get(0), Double.NEGATIVE_INFINITY, bound) : null;
    }

    private static @Nullable FormulaKernel wrapClamp(FormulaNode target, double min, double max) {
        Linear1 inner = matchLinear1(target);
        return inner != null
                ? new FormulaKernel.ClampAffine1Kernel(inner.index(), inner.scale(), inner.offset(), min, max)
                : null;
    }

    private static @Nullable FormulaKernel matchAffine2(FormulaNode node) {
        double offset = 0.0D;
        FormulaNode sumPart = node;
        if (node instanceof Binary(FormulaNode l, Lit(double b), FormulaOp op) && op == FormulaOp.ADD) {
            offset = b;
            sumPart = l;
        }
        if (!(sumPart instanceof Binary(FormulaNode l, FormulaNode r, FormulaOp op)) || op != FormulaOp.ADD) {
            return null;
        }
        Linear1 lx = matchScaledVar(l);
        Linear1 ly = matchScaledVar(r);
        if (lx == null || ly == null || lx.index() == ly.index()) {
            return null;
        }
        return new FormulaKernel.Affine2Kernel(lx.index(), lx.scale(), ly.index(), ly.scale(), offset);
    }

    private static @Nullable Linear1 matchLinear1(FormulaNode node) {
        Linear1 direct = matchScaledVar(node);
        if (direct != null) {
            return direct;
        }
        if (node instanceof Binary(FormulaNode l, Lit(double b), FormulaOp op) && op == FormulaOp.ADD) {
            Linear1 left = matchScaledVar(l);
            return left != null ? new Linear1(left.index(), left.scale(), b) : null;
        }
        return null;
    }

    private static @Nullable Linear1 matchScaledVar(FormulaNode node) {
        if (node instanceof Var v && isPlainVar(v)) {
            return new Linear1(v.index(), 1.0D, 0.0D);
        }
        if (node instanceof Unary(Var v, UnaryOp op) && op == UnaryOp.NEG && isPlainVar(v)) {
            return new Linear1(v.index(), -1.0D, 0.0D);
        }
        if (node instanceof Binary(FormulaNode l, FormulaNode r, FormulaOp op) && op == FormulaOp.MUL) {
            return matchScaledProduct(l, r);
        }
        return null;
    }

    private static @Nullable Linear1 matchScaledProduct(FormulaNode l, FormulaNode r) {
        if (l instanceof Lit(double c) && r instanceof Var v && isPlainVar(v)) {
            return new Linear1(v.index(), c, 0.0D);
        }
        if (r instanceof Lit(double c) && l instanceof Var v && isPlainVar(v)) {
            return new Linear1(v.index(), c, 0.0D);
        }
        return null;
    }

    private static boolean isPlainVar(Var v) {
        return !v.hasDefault() && v.index() >= 0;
    }

    private static FormulaNode liftConstants(FormulaNode node, DoubleArrayList liftedValues, StringBuilder shapeKey) {
        return switch (node) {
            case Lit(double v) -> liftLiteral(v, node, liftedValues, shapeKey);
            case Var v -> liftVar(v, shapeKey);
            case Unary u -> {
                shapeKey.append(u.op() == UnaryOp.NEG ? "U-(" : "U!(");
                FormulaNode inner = liftConstants(u.operand(), liftedValues, shapeKey);
                shapeKey.append(')');
                yield new Unary(inner, u.op());
            }
            case Binary b -> liftBinary(b, liftedValues, shapeKey);
            case Call c -> liftCall(c, liftedValues, shapeKey);
            case Ternary t -> {
                shapeKey.append("T(");
                FormulaNode cond = liftConstants(t.cond(), liftedValues, shapeKey);
                FormulaNode tr = liftConstants(t.trueExpr(), liftedValues, shapeKey);
                FormulaNode fa = liftConstants(t.falseExpr(), liftedValues, shapeKey);
                shapeKey.append(')');
                yield new Ternary(cond, tr, fa);
            }
        };
    }

    private static FormulaNode liftLiteral(double v, FormulaNode node, DoubleArrayList liftedValues, StringBuilder shapeKey) {
        if (v == 0.0D || v == 1.0D) {
            shapeKey.append('L').append(v == 0.0D ? '0' : '1').append(';');
            return node;
        }
        int slot = liftedValues.size();
        liftedValues.add(v);
        shapeKey.append('C').append(slot).append(';');
        return new Var("__c" + slot, -2 - slot, Double.NaN);
    }

    private static FormulaNode liftVar(Var v, StringBuilder shapeKey) {
        shapeKey.append('V').append(v.index());
        if (v.hasDefault()) {
            shapeKey.append(':').append(Double.doubleToLongBits(v.defaultVal()));
        }
        shapeKey.append(';');
        return v;
    }

    private static FormulaNode liftBinary(Binary b, DoubleArrayList liftedValues, StringBuilder shapeKey) {
        shapeKey.append('B').append(b.op().ordinal()).append('(');
        FormulaNode left = liftConstants(b.left(), liftedValues, shapeKey);
        FormulaNode right;
        if (b.op() == FormulaOp.POW && b.right() instanceof Lit(double exp) && isInlinePowerExponent(exp)) {
            shapeKey.append('P').append(exp).append(';');
            right = b.right();
        } else {
            right = liftConstants(b.right(), liftedValues, shapeKey);
        }
        shapeKey.append(')');
        return new Binary(left, right, b.op());
    }

    private static FormulaNode liftCall(Call c, DoubleArrayList liftedValues, StringBuilder shapeKey) {
        shapeKey.append('F').append(c.fn().ordinal()).append('[').append(c.args().size()).append("](");
        List<FormulaNode> next = new ArrayList<>(c.args().size());
        for (int i = 0, n = c.args().size(); i < n; i++) {
            next.add(liftConstants(c.args().get(i), liftedValues, shapeKey));
        }
        shapeKey.append(')');
        return new Call(c.fn(), List.copyOf(next));
    }

    private static boolean isInlinePowerExponent(double exp) {
        return exp == 0.5D || (FormulaAlgebra.isIntLiteral(exp) && exp >= -16.0D && exp <= 16.0D);
    }

    private static ShapeFactory defineShape(
            FormulaNode root, int arity, int varCount, int liftedCount, boolean safeMath
    ) {
        ClassDesc owner = ClassDesc.ofInternalName(PACKAGE_INTERNAL + "/FormulaJit$" + CLASS_COUNTER.incrementAndGet());
        ClassDesc superDesc = ARITY_BASES[arity];
        byte[] bytes = ClassFile.of().build(owner, cb -> {
            cb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER);
            cb.withSuperclass(superDesc);
            emitConstFieldsAndCtor(cb, owner, superDesc, liftedCount);
            emitPrimaryEval(cb, owner, root, arity, liftedCount, safeMath);
            if (arity > 0) {
                emitLazyEval(cb, owner, root, varCount, liftedCount, safeMath);
            }
        });
        assert ClassFile.of().verify(bytes).isEmpty() : ClassFile.of().verify(bytes);
        return instantiateFactory(bytes, liftedCount);
    }

    private static void emitConstFieldsAndCtor(ClassBuilder cb, ClassDesc owner, ClassDesc superDesc, int liftedCount) {
        if (liftedCount == 0) {
            cb.withMethodBody(INIT_NAME, MTD_void, ClassFile.ACC_PUBLIC, code ->
                    code.aload(0).invokespecial(superDesc, INIT_NAME, MTD_void).return_());
            return;
        }
        if (liftedCount <= FormulaEmitter.INLINE_CONST_FIELDS) {
            for (int i = 0; i < liftedCount; i++) {
                cb.withField("c" + i, CD_double, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
            }
        } else {
            cb.withField("k", CD_DOUBLE_ARRAY, ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
        }
        cb.withMethodBody(INIT_NAME, MTD_CTOR_ARRAY, ClassFile.ACC_PUBLIC, code -> {
            code.aload(0).invokespecial(superDesc, INIT_NAME, MTD_void);
            if (liftedCount <= FormulaEmitter.INLINE_CONST_FIELDS) {
                for (int i = 0; i < liftedCount; i++) {
                    code.aload(0).aload(1).loadConstant(i).daload().putfield(owner, "c" + i, CD_double);
                }
            } else {
                code.aload(0).aload(1).putfield(owner, "k", CD_DOUBLE_ARRAY);
            }
            code.return_();
        });
    }

    private static void emitPrimaryEval(
            ClassBuilder cb, ClassDesc owner, FormulaNode root, int arity, int liftedCount, boolean safeMath
    ) {
        if (arity <= 6) {
            ClassDesc[] params = new ClassDesc[arity];
            Arrays.fill(params, CD_double);
            cb.withMethodBody("eval" + arity, MethodTypeDesc.of(CD_double, params), ClassFile.ACC_PUBLIC, code -> {
                FormulaEmitter emitter = new FormulaEmitter(
                        owner, liftedCount, safeMath, (v, c) -> c.dload(1 + v.index() * 2)
                );
                emitter.emitValue(root, code);
                code.dreturn();
            });
            return;
        }
        cb.withMethodBody("evalArray", MTD_EVAL_ARRAY, ClassFile.ACC_PUBLIC, code -> {
            FormulaEmitter emitter = new FormulaEmitter(
                    owner, liftedCount, safeMath, (v, c) -> c.aload(1).loadConstant(v.index()).daload()
            );
            emitter.emitValue(root, code);
            code.dreturn();
        });
    }

    private static void emitLazyEval(
            ClassBuilder cb, ClassDesc owner, FormulaNode root, int varCount, int liftedCount, boolean safeMath
    ) {
        int[] usages = FormulaNode.countUsages(root, varCount);
        cb.withMethodBody("evalLazy", MTD_EVAL_LAZY, ClassFile.ACC_PUBLIC, code -> {
            FormulaEmitter emitter = new FormulaEmitter(
                    owner, liftedCount, safeMath, FormulaEmitter.lazyLoader(code, usages)
            );
            emitter.emitValue(root, code);
            code.dreturn();
        });
    }

    private static ShapeFactory instantiateFactory(byte[] bytes, int liftedCount) {
        try {
            MethodHandles.Lookup hidden = LOOKUP.defineHiddenClass(bytes, false);
            Class<?> cls = hidden.lookupClass();
            if (liftedCount == 0) {
                MethodHandle ctor = hidden.findConstructor(cls, MethodType.methodType(void.class))
                        .asType(MethodType.methodType(FormulaKernel.class));
                return new ShapeFactory((FormulaKernel) ctor.invokeExact(), null);
            }
            MethodHandle ctor = hidden.findConstructor(cls, MethodType.methodType(void.class, double[].class))
                    .asType(MethodType.methodType(FormulaKernel.class, double[].class));
            return new ShapeFactory(null, ctor);
        } catch (Error err) {
            throw err;
        } catch (Throwable ex) {
            throw new IllegalStateException("Failed to define hidden formula class", ex);
        }
    }
}
