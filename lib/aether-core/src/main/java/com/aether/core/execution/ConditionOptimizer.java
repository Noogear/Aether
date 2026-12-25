package com.aether.core.execution;

import com.aether.core.execution.ConditionExpr.All;
import com.aether.core.execution.ConditionExpr.And;
import com.aether.core.execution.ConditionExpr.Any;
import com.aether.core.execution.ConditionExpr.Compare;
import com.aether.core.execution.ConditionExpr.Const;
import com.aether.core.execution.ConditionExpr.Custom;
import com.aether.core.execution.ConditionExpr.MathTest;
import com.aether.core.execution.ConditionExpr.Not;
import com.aether.core.execution.ConditionExpr.NumCheck;
import com.aether.core.execution.ConditionExpr.Or;
import com.aether.core.execution.ConditionExpr.Perm;
import com.aether.core.execution.ConditionExpr.StringOp;
import com.aether.core.execution.ConditionExpr.Truthy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Compile-time optimizer for {@link ConditionExpr} performing constant folding, dead-branch
 * elimination, pure clause deduplication, and cost-ordered short-circuit reordering.
 */
final class ConditionOptimizer {

    private static final ExecutionContext STATIC_CTX = ExecutionContext.create();
    private static final Comparator<ConditionExpr> BY_COST = Comparator.comparingInt(ConditionOptimizer::estimateCost);

    private ConditionOptimizer() {}

    static ConditionExpr optimize(ConditionExpr node) {
        return switch (node) {
            case Const c -> c;
            case Not(ConditionExpr inner) -> optimizeNot(optimize(inner));
            case And a -> optimizeChain(a, true);
            case All a -> optimizeChain(a, true);
            case Or o -> optimizeChain(o, false);
            case Any o -> optimizeChain(o, false);
            case MathTest m -> foldIfStatic(m.expr().isConstant(), m);
            case Perm p -> p;
            case NumCheck n -> foldIfStatic(n.expr().isStatic(), n);
            case Truthy t -> foldIfStatic(t.expr().isStatic(), t);
            case Compare c -> foldIfStatic(c.left().isStatic() && c.right().isStatic(), c);
            case StringOp s -> foldIfStatic(s.left().isStatic() && s.right().isStatic(), s);
            case Custom c -> c;
        };
    }

    private static ConditionExpr foldIfStatic(boolean isStatic, ConditionExpr node) {
        return isStatic ? constantOf(node.test(STATIC_CTX)) : node;
    }

    private static ConditionExpr optimizeNot(ConditionExpr inner) {
        if (inner instanceof Const(boolean value)) {
            return constantOf(!value);
        }
        if (inner instanceof Not(ConditionExpr nested)) {
            return nested;
        }
        return new Not(inner);
    }

    private static ConditionExpr optimizeChain(ConditionExpr root, boolean isAnd) {
        List<ConditionExpr> flat = new ArrayList<>(4);
        collectChain(root, isAnd, flat);
        List<ConditionExpr> kept = new ArrayList<>(flat.size());
        boolean allPure = true;
        for (int i = 0, n = flat.size(); i < n; i++) {
            ConditionExpr clause = optimize(flat.get(i));
            if (clause instanceof Const(boolean val)) {
                if (isAnd != val) {
                    return constantOf(!isAnd);
                }
                continue;
            }
            if (!isPure(clause)) {
                allPure = false;
                kept.add(clause);
            } else if (!kept.contains(clause)) {
                kept.add(clause);
            }
        }
        if (kept.isEmpty()) {
            return constantOf(isAnd);
        }
        if (kept.size() == 1) {
            return kept.getFirst();
        }
        if (allPure) {
            kept.sort(BY_COST);
        }
        return buildChain(kept, isAnd);
    }

    private static ConditionExpr buildChain(List<ConditionExpr> kept, boolean isAnd) {
        if (kept.size() == 2) {
            return isAnd ? new And(kept.get(0), kept.get(1)) : new Or(kept.get(0), kept.get(1));
        }
        return isAnd ? new All(kept) : new Any(kept);
    }

    private static void collectChain(ConditionExpr node, boolean isAnd, List<ConditionExpr> out) {
        if (isAnd && node instanceof And(ConditionExpr l, ConditionExpr r)) {
            collectChain(l, true, out);
            collectChain(r, true, out);
            return;
        }
        if (isAnd && node instanceof All(List<ConditionExpr> clauses)) {
            for (int i = 0, n = clauses.size(); i < n; i++) {
                collectChain(clauses.get(i), true, out);
            }
            return;
        }
        if (!isAnd && node instanceof Or(ConditionExpr l, ConditionExpr r)) {
            collectChain(l, false, out);
            collectChain(r, false, out);
            return;
        }
        if (!isAnd && node instanceof Any(List<ConditionExpr> clauses)) {
            for (int i = 0, n = clauses.size(); i < n; i++) {
                collectChain(clauses.get(i), false, out);
            }
            return;
        }
        out.add(node);
    }

    static boolean isPure(ConditionExpr node) {
        return switch (node) {
            case MathTest m -> !m.expr().hasRandom();
            case Custom c -> {
                ConditionType resolved = c.type().valueOrNull();
                yield resolved != null && resolved.isPure();
            }
            case Not(ConditionExpr inner) -> isPure(inner);
            case And(ConditionExpr l, ConditionExpr r) -> isPure(l) && isPure(r);
            case Or(ConditionExpr l, ConditionExpr r) -> isPure(l) && isPure(r);
            case All(List<ConditionExpr> list) -> allPure(list);
            case Any(List<ConditionExpr> list) -> allPure(list);
            case Const _, Perm _, NumCheck _, Truthy _, Compare _, StringOp _ -> true;
        };
    }

    private static boolean allPure(List<ConditionExpr> list) {
        for (int i = 0, n = list.size(); i < n; i++) {
            if (!isPure(list.get(i))) {
                return false;
            }
        }
        return true;
    }

    static int estimateCost(ConditionExpr node) {
        return switch (node) {
            case Const _ -> 0;
            case Not(ConditionExpr inner) -> estimateCost(inner);
            case NumCheck n -> 1 + textCost(n.expr());
            case Truthy t -> 1 + textCost(t.expr());
            case Compare c -> 1 + textCost(c.left()) + textCost(c.right());
            case StringOp s -> 2 + textCost(s.left()) + textCost(s.right());
            case MathTest m -> 1 + m.expr().activeParamCount() * 2 + m.expr().activePlaceholderCount() * 10;
            case Perm p -> 5 + textCost(p.node());
            case Custom c -> {
                ConditionType resolved = c.type().valueOrNull();
                yield (resolved != null ? resolved.estimatedCost() : 10) + c.args().estimatedCost();
            }
            case And(ConditionExpr l, ConditionExpr r) -> estimateCost(l) + estimateCost(r);
            case Or(ConditionExpr l, ConditionExpr r) -> estimateCost(l) + estimateCost(r);
            case All(List<ConditionExpr> list) -> sumCost(list);
            case Any(List<ConditionExpr> list) -> sumCost(list);
        };
    }

    private static int textCost(CompiledText text) {
        return (text.hasParams() ? 2 : 0) + text.placeholderCount() * 10;
    }

    private static int sumCost(List<ConditionExpr> list) {
        int total = 0;
        for (int i = 0, n = list.size(); i < n; i++) {
            total += estimateCost(list.get(i));
        }
        return total;
    }

    private static Const constantOf(boolean value) {
        return value ? ConditionExpr.ALWAYS_TRUE : ConditionExpr.ALWAYS_FALSE;
    }
}
