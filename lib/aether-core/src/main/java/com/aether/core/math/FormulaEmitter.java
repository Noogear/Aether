package com.aether.core.math;

import com.aether.core.math.FormulaNode.Binary;
import com.aether.core.math.FormulaNode.Call;
import com.aether.core.math.FormulaNode.Lit;
import com.aether.core.math.FormulaNode.Ternary;
import com.aether.core.math.FormulaNode.Unary;
import com.aether.core.math.FormulaNode.UnaryOp;
import com.aether.core.math.FormulaNode.Var;

import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.TypeKind;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.function.IntToDoubleFunction;

import static java.lang.constant.ConstantDescs.CD_boolean;
import static java.lang.constant.ConstantDescs.CD_double;
import static java.lang.constant.ConstantDescs.CD_int;

/**
 * Package-private {@link FormulaNode} to JVM bytecode emitter featuring direct short-circuit
 * control-flow jumps, {@link Math#fma} fusion, integer-power unrolling, lifted constant fields,
 * and lazy at-most-once variable loading.
 */
final class FormulaEmitter {

    static final int INLINE_CONST_FIELDS = 6;
    private static final ClassDesc CD_INT_TO_DOUBLE = ClassDesc.of(IntToDoubleFunction.class.getName());
    private static final MethodTypeDesc MTD_APPLY_DOUBLE = MethodTypeDesc.of(CD_double, CD_int);
    private static final MethodTypeDesc MTD_FMA = MethodTypeDesc.of(CD_double, CD_double, CD_double, CD_double);
    private static final MethodTypeDesc MTD_D2 = MethodTypeDesc.of(CD_double, CD_double, CD_double);
    private static final MethodTypeDesc MTD_D1 = MethodTypeDesc.of(CD_double, CD_double);
    private static final MethodTypeDesc MTD_TRUTHY = MethodTypeDesc.of(CD_boolean, CD_double);

    @FunctionalInterface
    interface VarLoader {
        void emit(Var var, CodeBuilder cb);
    }

    private final ClassDesc ownerClass;
    private final int liftedConstCount;
    private final boolean safeMath;
    private final VarLoader varLoader;

    FormulaEmitter(ClassDesc ownerClass, int liftedConstCount, boolean safeMath, VarLoader varLoader) {
        this.ownerClass = ownerClass;
        this.liftedConstCount = liftedConstCount;
        this.safeMath = safeMath;
        this.varLoader = varLoader;
    }

    void emitValue(FormulaNode node, CodeBuilder cb) {
        switch (node) {
            case Lit(double v) -> cb.loadConstant(v);
            case Var v -> emitVarOrConst(v, cb);
            case Unary u -> emitUnary(u, cb);
            case Binary b -> emitBinary(b, cb);
            case Call c -> emitCall(c, cb);
            case Ternary t -> emitTernary(t, cb);
        }
    }

    private void emitVarOrConst(Var v, CodeBuilder cb) {
        if (v.index() <= -2) {
            emitLiftedConst(-2 - v.index(), cb);
            return;
        }
        varLoader.emit(v, cb);
        if (v.hasDefault()) {
            cb.loadConstant(v.defaultVal());
            cb.invokestatic(FormulaFn.CD_RUNTIME, "orDefault", MTD_D2);
        }
    }

    private void emitLiftedConst(int slot, CodeBuilder cb) {
        if (liftedConstCount <= INLINE_CONST_FIELDS) {
            cb.aload(0).getfield(ownerClass, "c" + slot, CD_double);
        } else {
            cb.aload(0).getfield(ownerClass, "k", CD_double.arrayType()).loadConstant(slot).daload();
        }
    }

    private void emitUnary(Unary u, CodeBuilder cb) {
        if (u.op() == UnaryOp.NEG) {
            emitValue(u.operand(), cb);
            cb.dneg();
            return;
        }
        emitBooleanResult(u, cb);
    }

    private void emitCall(Call c, CodeBuilder cb) {
        for (int i = 0, n = c.args().size(); i < n; i++) {
            emitValue(c.args().get(i), cb);
        }
        c.fn().emit(cb, c.args().size(), safeMath);
    }

    private void emitTernary(Ternary t, CodeBuilder cb) {
        Label falseLabel = cb.newLabel();
        Label endLabel = cb.newLabel();
        emitJumpIfFalse(t.cond(), falseLabel, cb);
        emitValue(t.trueExpr(), cb);
        cb.goto_(endLabel).labelBinding(falseLabel);
        emitValue(t.falseExpr(), cb);
        cb.labelBinding(endLabel);
    }

    private void emitBinary(Binary b, CodeBuilder cb) {
        FormulaOp op = b.op();
        if (op.isComparison() || op.isLogical()) {
            emitBooleanResult(b, cb);
            return;
        }
        if (op == FormulaOp.POW && b.right() instanceof Lit(double exp) && emitSpecialPower(b.left(), exp, cb)) {
            return;
        }
        if ((op == FormulaOp.ADD || op == FormulaOp.SUB) && tryEmitFma(b, cb)) {
            return;
        }
        emitValue(b.left(), cb);
        emitValue(b.right(), cb);
        emitArithmeticOp(op, cb);
    }

    private boolean tryEmitFma(Binary b, CodeBuilder cb) {
        if (b.left() instanceof Binary(FormulaNode x, FormulaNode y, FormulaOp lop) && lop == FormulaOp.MUL) {
            emitValue(x, cb);
            emitValue(y, cb);
            emitValue(b.right(), cb);
            if (b.op() == FormulaOp.SUB) {
                cb.dneg();
            }
            cb.invokestatic(FormulaFn.CD_MATH, "fma", MTD_FMA);
            return true;
        }
        if (b.op() == FormulaOp.ADD
                && b.right() instanceof Binary(FormulaNode x, FormulaNode y, FormulaOp rop)
                && rop == FormulaOp.MUL && FormulaNode.isPure(b.left())) {
            emitValue(x, cb);
            emitValue(y, cb);
            emitValue(b.left(), cb);
            cb.invokestatic(FormulaFn.CD_MATH, "fma", MTD_FMA);
            return true;
        }
        return false;
    }

    private void emitArithmeticOp(FormulaOp op, CodeBuilder cb) {
        switch (op) {
            case ADD -> cb.dadd();
            case SUB -> cb.dsub();
            case MUL -> cb.dmul();
            case DIV -> emitDiv(cb);
            case MOD -> emitMod(cb);
            case POW -> cb.invokestatic(FormulaFn.CD_MATH, "pow", MTD_D2);
            default -> throw new IllegalStateException("Non-arithmetic op: " + op);
        }
    }

    private void emitDiv(CodeBuilder cb) {
        if (safeMath) {
            cb.invokestatic(FormulaFn.CD_RUNTIME, "safeDiv", MTD_D2);
        } else {
            cb.ddiv();
        }
    }

    private void emitMod(CodeBuilder cb) {
        if (safeMath) {
            cb.invokestatic(FormulaFn.CD_RUNTIME, "safeMod", MTD_D2);
        } else {
            cb.drem();
        }
    }

    private boolean emitSpecialPower(FormulaNode base, double exp, CodeBuilder cb) {
        if (emitInlineSmallPower(base, exp, cb)) {
            return true;
        }
        if (exp == 0.5D) {
            emitValue(base, cb);
            cb.invokestatic(safeMath ? FormulaFn.CD_RUNTIME : FormulaFn.CD_MATH, safeMath ? "safeSqrt" : "sqrt", MTD_D1);
            return true;
        }
        if (FormulaAlgebra.isIntLiteral(exp) && exp >= -16.0D && exp <= 16.0D && exp != 0.0D) {
            emitBinaryExp(base, (int) exp, cb);
            return true;
        }
        return false;
    }

    private boolean emitInlineSmallPower(FormulaNode base, double exp, CodeBuilder cb) {
        if (exp == 2.0D) {
            emitValue(base, cb);
            cb.dup2().dmul();
            return true;
        }
        if (exp == 3.0D) {
            emitValue(base, cb);
            cb.dup2().dup2().dmul().dmul();
            return true;
        }
        if (exp == 4.0D) {
            emitValue(base, cb);
            cb.dup2().dmul().dup2().dmul();
            return true;
        }
        if (exp == -1.0D) {
            cb.dconst_1();
            emitValue(base, cb);
            emitDiv(cb);
            return true;
        }
        return false;
    }

    private void emitBinaryExp(FormulaNode base, int intExp, CodeBuilder cb) {
        emitValue(base, cb);
        int baseSlot = cb.allocateLocal(TypeKind.DOUBLE);
        cb.dstore(baseSlot);
        int exp = Math.abs(intExp);
        int accSlot = -1;
        while (exp > 0) {
            if ((exp & 1) != 0) {
                if (accSlot < 0) {
                    accSlot = cb.allocateLocal(TypeKind.DOUBLE);
                    cb.dload(baseSlot).dstore(accSlot);
                } else {
                    cb.dload(accSlot).dload(baseSlot).dmul().dstore(accSlot);
                }
            }
            exp >>>= 1;
            if (exp > 0) {
                cb.dload(baseSlot).dup2().dmul().dstore(baseSlot);
            }
        }
        if (intExp < 0) {
            cb.dconst_1().dload(accSlot);
            emitDiv(cb);
        } else {
            cb.dload(accSlot);
        }
    }

    private void emitBooleanResult(FormulaNode cond, CodeBuilder cb) {
        Label falseLabel = cb.newLabel();
        Label endLabel = cb.newLabel();
        emitJumpIfFalse(cond, falseLabel, cb);
        cb.dconst_1().goto_(endLabel).labelBinding(falseLabel).dconst_0().labelBinding(endLabel);
    }

    private void emitJumpIfFalse(FormulaNode cond, Label falseLabel, CodeBuilder cb) {
        if (cond instanceof Unary(FormulaNode inner, UnaryOp uo) && uo == UnaryOp.NOT) {
            emitJumpIfTrue(inner, falseLabel, cb);
            return;
        }
        if (cond instanceof Binary b && emitBinaryJump(b, falseLabel, false, cb)) {
            return;
        }
        emitValue(cond, cb);
        cb.invokestatic(FormulaFn.CD_RUNTIME, "isTruthy", MTD_TRUTHY).ifeq(falseLabel);
    }

    private void emitJumpIfTrue(FormulaNode cond, Label trueLabel, CodeBuilder cb) {
        if (cond instanceof Unary(FormulaNode inner, UnaryOp uo) && uo == UnaryOp.NOT) {
            emitJumpIfFalse(inner, trueLabel, cb);
            return;
        }
        if (cond instanceof Binary b && emitBinaryJump(b, trueLabel, true, cb)) {
            return;
        }
        emitValue(cond, cb);
        cb.invokestatic(FormulaFn.CD_RUNTIME, "isTruthy", MTD_TRUTHY).ifne(trueLabel);
    }

    private boolean emitBinaryJump(Binary b, Label target, boolean jumpOnTrue, CodeBuilder cb) {
        FormulaOp op = b.op();
        if (op == FormulaOp.AND || op == FormulaOp.OR) {
            boolean shortMatches = (op == FormulaOp.OR) == jumpOnTrue;
            if (shortMatches) {
                emitJump(b.left(), target, jumpOnTrue, cb);
                emitJump(b.right(), target, jumpOnTrue, cb);
            } else {
                Label fallthrough = cb.newLabel();
                emitJump(b.left(), fallthrough, !jumpOnTrue, cb);
                emitJump(b.right(), target, jumpOnTrue, cb);
                cb.labelBinding(fallthrough);
            }
            return true;
        }
        if (op.isComparison()) {
            emitCompareJump(b, target, jumpOnTrue, cb);
            return true;
        }
        return false;
    }

    private void emitJump(FormulaNode cond, Label target, boolean jumpOnTrue, CodeBuilder cb) {
        if (jumpOnTrue) {
            emitJumpIfTrue(cond, target, cb);
        } else {
            emitJumpIfFalse(cond, target, cb);
        }
    }

    private void emitCompareJump(Binary b, Label target, boolean jumpOnTrue, CodeBuilder cb) {
        emitValue(b.left(), cb);
        emitValue(b.right(), cb);
        if (jumpOnTrue) {
            switch (b.op()) {
                case EQ -> cb.dcmpl().ifeq(target);
                case NEQ -> cb.dcmpl().ifne(target);
                case GT -> cb.dcmpl().ifgt(target);
                case GTE -> cb.dcmpl().ifge(target);
                case LT -> cb.dcmpg().iflt(target);
                case LTE -> cb.dcmpg().ifle(target);
                default -> throw new IllegalStateException("Non-comparison op: " + b.op());
            }
            return;
        }
        switch (b.op()) {
            case EQ -> cb.dcmpl().ifne(target);
            case NEQ -> cb.dcmpl().ifeq(target);
            case GT -> cb.dcmpl().ifle(target);
            case GTE -> cb.dcmpl().iflt(target);
            case LT -> cb.dcmpg().ifge(target);
            case LTE -> cb.dcmpg().ifgt(target);
            default -> throw new IllegalStateException("Non-comparison op: " + b.op());
        }
    }

    static VarLoader lazyLoader(CodeBuilder cb, int[] usages) {
        int[] cacheSlots = new int[usages.length];
        int maskSlot = -1;
        for (int i = 0; i < usages.length; i++) {
            if (usages[i] >= 2 && i < 31) {
                if (maskSlot < 0) {
                    maskSlot = cb.allocateLocal(TypeKind.INT);
                    cb.iconst_0().istore(maskSlot);
                }
                int slot = cb.allocateLocal(TypeKind.DOUBLE);
                cb.dconst_0().dstore(slot);
                cacheSlots[i] = slot;
            } else {
                cacheSlots[i] = -1;
            }
        }
        int finalMaskSlot = maskSlot;
        return (var, code) -> emitLazyRead(var.index(), cacheSlots, finalMaskSlot, code);
    }

    private static void emitLazyRead(int idx, int[] cacheSlots, int maskSlot, CodeBuilder cb) {
        if (idx >= cacheSlots.length || cacheSlots[idx] < 0) {
            cb.aload(1).loadConstant(idx).invokeinterface(CD_INT_TO_DOUBLE, "applyAsDouble", MTD_APPLY_DOUBLE);
            return;
        }
        int bit = 1 << idx;
        int slot = cacheSlots[idx];
        Label hitLabel = cb.newLabel();
        Label doneLabel = cb.newLabel();
        cb.iload(maskSlot).loadConstant(bit).iand().ifne(hitLabel);
        cb.aload(1).loadConstant(idx).invokeinterface(CD_INT_TO_DOUBLE, "applyAsDouble", MTD_APPLY_DOUBLE);
        cb.dup2().dstore(slot);
        cb.iload(maskSlot).loadConstant(bit).ior().istore(maskSlot);
        cb.goto_(doneLabel).labelBinding(hitLabel).dload(slot).labelBinding(doneLabel);
    }
}
