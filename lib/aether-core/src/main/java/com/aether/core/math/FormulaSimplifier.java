package com.aether.core.math;

import com.aether.core.math.FormulaNode.Binary;
import com.aether.core.math.FormulaNode.Call;
import com.aether.core.math.FormulaNode.Lit;
import com.aether.core.math.FormulaNode.Ternary;
import com.aether.core.math.FormulaNode.Unary;
import com.aether.core.math.FormulaNode.UnaryOp;
import com.aether.core.math.FormulaNode.Var;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Package-private fixed-point algebraic canonicalizer, function-call coalescer,
 * dead-branch eliminator, and cost-ordered boolean chain optimizer for {@link FormulaEngine}.
 */
final class FormulaSimplifier {

    private static final int MAX_PASSES = 8;
    private static final Comparator<FormulaNode> BY_COST = Comparator.comparingInt(FormulaNode::estimateCost);

    private FormulaSimplifier() {}

    static FormulaNode canonicalize(FormulaNode root, Map<String, Double> constants, boolean safeMath) {
        FormulaNode substituted = constants.isEmpty() ? root : FormulaNode.substitute(root, constants);
        return canonicalize(substituted, safeMath);
    }

    static FormulaNode canonicalize(FormulaNode root, boolean safeMath) {
        FormulaNode cur = root;
        for (int pass = 0; pass < MAX_PASSES; pass++) {
            FormulaNode next = simplify(cur, safeMath);
            if (next.equals(cur)) {
                return cur;
            }
            cur = next;
        }
        return cur;
    }

    static FormulaNode simplify(FormulaNode node, boolean safeMath) {
        return switch (node) {
            case Lit(double v) -> v == 0.0D ? new Lit(0.0D) : node;
            case Var v -> v;
            case Unary u -> simplifyUnary(u, safeMath);
            case Binary b -> simplifyBinary(b, safeMath);
            case Call c -> simplifyCall(c, safeMath);
            case Ternary t -> simplifyTernary(t, safeMath);
        };
    }

    private static FormulaNode simplifyUnary(Unary u, boolean safeMath) {
        FormulaNode inner = simplify(u.operand(), safeMath);
        return u.op() == UnaryOp.NEG ? negate(inner) : invert(inner);
    }

    private static FormulaNode negate(FormulaNode op) {
        return switch (op) {
            case Lit(double v) -> new Lit(v == 0.0D ? 0.0D : -v);
            case Unary(FormulaNode inner, UnaryOp uo) when uo == UnaryOp.NEG -> inner;
            case Binary(FormulaNode l, FormulaNode r, FormulaOp bop) when bop == FormulaOp.MUL -> negateMul(l, r, op);
            case Binary(FormulaNode l, FormulaNode r, FormulaOp bop) when bop == FormulaOp.ADD ->
                    new Binary(negate(l), negate(r), FormulaOp.ADD);
            case Binary(FormulaNode l, FormulaNode r, FormulaOp bop) when bop == FormulaOp.SUB ->
                    new Binary(r, negate(l), FormulaOp.ADD);
            default -> new Unary(op, UnaryOp.NEG);
        };
    }

    private static FormulaNode negateMul(FormulaNode l, FormulaNode r, FormulaNode original) {
        if (l instanceof Lit(double c)) {
            return new Binary(new Lit(-c), r, FormulaOp.MUL);
        }
        if (r instanceof Lit(double c)) {
            return new Binary(new Lit(-c), l, FormulaOp.MUL);
        }
        return new Unary(original, UnaryOp.NEG);
    }

    private static FormulaNode invert(FormulaNode inner) {
        if (inner instanceof Lit(double v)) {
            return new Lit(FormulaMath.isTruthy(v) ? 0.0D : 1.0D);
        }
        if (inner instanceof Binary(FormulaNode l, FormulaNode r, FormulaOp op)) {
            if (op == FormulaOp.EQ) {
                return new Binary(l, r, FormulaOp.NEQ);
            }
            if (op == FormulaOp.NEQ) {
                return new Binary(l, r, FormulaOp.EQ);
            }
        }
        return new Unary(inner, UnaryOp.NOT);
    }

    private static FormulaNode simplifyBinary(Binary b, boolean safeMath) {
        FormulaOp op = b.op();
        if (op == FormulaOp.ADD || op == FormulaOp.SUB) {
            return FormulaAlgebra.simplifySum(b, safeMath);
        }
        if (op == FormulaOp.MUL || op == FormulaOp.DIV) {
            return FormulaAlgebra.simplifyProduct(b, safeMath);
        }
        if (op == FormulaOp.AND || op == FormulaOp.OR) {
            return simplifyLogicalChain(b, op, safeMath);
        }
        return simplifyOtherBinary(b, op, safeMath);
    }

    private static FormulaNode simplifyOtherBinary(Binary b, FormulaOp op, boolean safeMath) {
        FormulaNode left = simplify(b.left(), safeMath);
        FormulaNode right = simplify(b.right(), safeMath);
        if (left instanceof Lit(double lv) && right instanceof Lit(double rv)) {
            double res = op.apply(lv, rv, safeMath);
            return new Lit(res == 0.0D ? 0.0D : res);
        }
        FormulaNode special = simplifyPowerOrMod(op, left, right);
        if (special != null) {
            return special;
        }
        return (left.equals(b.left()) && right.equals(b.right())) ? b : new Binary(left, right, op);
    }

    private static @Nullable FormulaNode simplifyPowerOrMod(FormulaOp op, FormulaNode left, FormulaNode right) {
        if (op == FormulaOp.POW && right instanceof Lit(double exp)) {
            return simplifyPower(left, exp);
        }
        if (op == FormulaOp.MOD && left instanceof Lit(double lv) && lv == 0.0D && FormulaNode.isPure(right)) {
            return new Lit(0.0D);
        }
        return null;
    }

    private static @Nullable FormulaNode simplifyPower(FormulaNode left, double exp) {
        if (exp == 0.0D && FormulaNode.isPure(left)) {
            return new Lit(1.0D);
        }
        if (exp == 1.0D) {
            return left;
        }
        if (!FormulaAlgebra.isIntLiteral(exp)) {
            return null;
        }
        if (left instanceof Binary(FormulaNode base, Lit(double innerExp), FormulaOp op)
                && op == FormulaOp.POW && FormulaAlgebra.isIntLiteral(innerExp)) {
            return new Binary(base, new Lit(innerExp * exp), FormulaOp.POW);
        }
        if (left instanceof Binary(Lit(double c), FormulaNode base, FormulaOp op)
                && op == FormulaOp.MUL && exp >= 1.0D && exp <= 8.0D) {
            return new Binary(new Lit(Math.pow(c, exp)), new Binary(base, new Lit(exp), FormulaOp.POW), FormulaOp.MUL);
        }
        return null;
    }

    private static FormulaNode simplifyLogicalChain(Binary root, FormulaOp op, boolean safeMath) {
        boolean isAnd = op == FormulaOp.AND;
        List<FormulaNode> flat = new ArrayList<>(4);
        collectChain(root, op, flat);
        List<FormulaNode> kept = new ArrayList<>(flat.size());
        Set<String> seen = new HashSet<>(flat.size() * 2);
        boolean allPure = true;
        for (int i = 0, n = flat.size(); i < n; i++) {
            FormulaNode clause = simplify(flat.get(i), safeMath);
            if (clause instanceof Lit(double v)) {
                if (isAnd != FormulaMath.isTruthy(v)) {
                    return new Lit(isAnd ? 0.0D : 1.0D);
                }
                continue;
            }
            if (!FormulaNode.isPure(clause)) {
                allPure = false;
                kept.add(clause);
            } else if (seen.add(FormulaNode.structuralKey(clause))) {
                kept.add(clause);
            }
        }
        if (kept.isEmpty()) {
            return new Lit(isAnd ? 1.0D : 0.0D);
        }
        if (allPure && kept.size() > 1) {
            kept.sort(BY_COST);
        }
        return foldChain(kept, op);
    }

    private static void collectChain(FormulaNode node, FormulaOp op, List<FormulaNode> out) {
        if (node instanceof Binary(FormulaNode l, FormulaNode r, FormulaOp bop) && bop == op) {
            collectChain(l, op, out);
            collectChain(r, op, out);
            return;
        }
        out.add(node);
    }

    private static FormulaNode foldChain(List<FormulaNode> kept, FormulaOp op) {
        FormulaNode result = kept.getFirst();
        for (int i = 1, n = kept.size(); i < n; i++) {
            result = new Binary(result, kept.get(i), op);
        }
        return result;
    }

    private static FormulaNode simplifyTernary(Ternary t, boolean safeMath) {
        FormulaNode cond = simplify(t.cond(), safeMath);
        if (cond instanceof Lit(double cv)) {
            return simplify(FormulaMath.isTruthy(cv) ? t.trueExpr() : t.falseExpr(), safeMath);
        }
        if (cond instanceof Unary(FormulaNode inner, UnaryOp uo) && uo == UnaryOp.NOT) {
            return simplifyTernary(new Ternary(inner, t.falseExpr(), t.trueExpr()), safeMath);
        }
        FormulaNode tr = simplify(t.trueExpr(), safeMath);
        FormulaNode fa = simplify(t.falseExpr(), safeMath);
        return FormulaNode.isPure(cond) && tr.equals(fa) ? tr : new Ternary(cond, tr, fa);
    }

    private static FormulaNode simplifyCall(Call call, boolean safeMath) {
        List<FormulaNode> args = new ArrayList<>(call.args().size());
        boolean allLit = true;
        for (int i = 0, n = call.args().size(); i < n; i++) {
            FormulaNode s = simplify(call.args().get(i), safeMath);
            args.add(s);
            if (!(s instanceof Lit)) {
                allLit = false;
            }
        }
        FormulaFn fn = call.fn();
        if (fn.isFoldable() && allLit) {
            return foldCallLiterals(fn, args, safeMath);
        }
        FormulaNode special = simplifySpecialCall(fn, args, safeMath);
        if (special != null) {
            return special;
        }
        return args.equals(call.args()) ? call : new Call(fn, List.copyOf(args));
    }

    private static @Nullable FormulaNode simplifySpecialCall(FormulaFn fn, List<FormulaNode> args, boolean safeMath) {
        if (fn == FormulaFn.POW && args.size() == 2) {
            return simplify(new Binary(args.get(0), args.get(1), FormulaOp.POW), safeMath);
        }
        if (fn == FormulaFn.LERP && args.size() == 3) {
            return simplifyLerp(args, safeMath);
        }
        if (fn == FormulaFn.CLAMP) {
            return simplifyClamp(args);
        }
        if (fn == FormulaFn.MAX || fn == FormulaFn.MIN) {
            return simplifyMinMax(fn, args);
        }
        return null;
    }

    private static FormulaNode foldCallLiterals(FormulaFn fn, List<FormulaNode> args, boolean safeMath) {
        double[] vals = new double[args.size()];
        for (int i = 0; i < vals.length; i++) {
            vals[i] = ((Lit) args.get(i)).value();
        }
        double out = fn.apply(vals, safeMath);
        return new Lit(out == 0.0D ? 0.0D : out);
    }

    private static @Nullable FormulaNode simplifyLerp(List<FormulaNode> args, boolean safeMath) {
        FormulaNode a = args.get(0);
        FormulaNode b = args.get(1);
        FormulaNode t = args.get(2);
        if (t instanceof Lit(double tv)) {
            if (tv == 0.0D && FormulaNode.isPure(b)) {
                return a;
            }
            if (tv == 1.0D && FormulaNode.isPure(a)) {
                return b;
            }
        }
        if (a instanceof Lit(double av) && b instanceof Lit(double bv)) {
            FormulaNode scaled = simplify(new Binary(new Lit(bv - av), t, FormulaOp.MUL), safeMath);
            return FormulaAlgebra.simplifySum(new Binary(scaled, new Lit(av), FormulaOp.ADD), safeMath);
        }
        return null;
    }

    private static FormulaNode simplifyMinMax(FormulaFn fn, List<FormulaNode> args) {
        FormulaNode a = args.get(0);
        FormulaNode b = args.get(1);
        if (a instanceof Lit && !(b instanceof Lit)) {
            FormulaNode tmp = a;
            a = b;
            b = tmp;
        }
        if (b instanceof Lit(double bound)) {
            FormulaNode merged = mergeBound(fn, a, bound);
            if (merged != null) {
                return merged;
            }
        }
        return new Call(fn, List.of(a, b));
    }

    private static @Nullable FormulaNode mergeBound(FormulaFn outer, FormulaNode a, double bound) {
        if (!(a instanceof Call(FormulaFn inner, List<FormulaNode> ia))
                || ia.size() != 2 || !(ia.get(1) instanceof Lit(double v))) {
            return null;
        }
        return switch (inner) {
            case MAX -> outer == FormulaFn.MAX
                    ? new Call(FormulaFn.MAX, List.of(ia.get(0), new Lit(Math.max(bound, v))))
                    : (v <= bound ? clampOrConst(ia.get(0), v, bound) : null);
            case MIN -> outer == FormulaFn.MIN
                    ? new Call(FormulaFn.MIN, List.of(ia.get(0), new Lit(Math.min(bound, v))))
                    : (bound <= v ? clampOrConst(ia.get(0), bound, v) : null);
            default -> null;
        };
    }

    private static FormulaNode simplifyClamp(List<FormulaNode> args) {
        if (!(args.get(1) instanceof Lit(double lo)) || !(args.get(2) instanceof Lit(double hi))) {
            return new Call(FormulaFn.CLAMP, List.copyOf(args));
        }
        if (lo == hi && FormulaNode.isPure(args.get(0))) {
            return new Lit(lo);
        }
        if (args.get(0) instanceof Call(FormulaFn inner, List<FormulaNode> ia)
                && inner == FormulaFn.CLAMP && ia.size() == 3
                && ia.get(1) instanceof Lit(double lo2) && ia.get(2) instanceof Lit(double hi2)) {
            double nLo = Math.max(lo, lo2);
            double nHi = Math.min(hi, hi2);
            if (nLo <= nHi) {
                return clampOrConst(ia.get(0), nLo, nHi);
            }
        }
        return new Call(FormulaFn.CLAMP, List.copyOf(args));
    }

    private static FormulaNode clampOrConst(FormulaNode expr, double lo, double hi) {
        return (lo == hi && FormulaNode.isPure(expr)) ? new Lit(lo) : new Call(FormulaFn.CLAMP, List.of(expr, new Lit(lo), new Lit(hi)));
    }
}
