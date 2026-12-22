package com.aether.engine.ui.view.core;

import com.aether.engine.text.CompiledRichText;
import com.aether.engine.ui.view.core.ViewCondition.All;
import com.aether.engine.ui.view.core.ViewCondition.And;
import com.aether.engine.ui.view.core.ViewCondition.Any;
import com.aether.engine.ui.view.core.ViewCondition.Compare;
import com.aether.engine.ui.view.core.ViewCondition.Const;
import com.aether.engine.ui.view.core.ViewCondition.EvalContext;
import com.aether.engine.ui.view.core.ViewCondition.MathTest;
import com.aether.engine.ui.view.core.ViewCondition.Not;
import com.aether.engine.ui.view.core.ViewCondition.NumCheck;
import com.aether.engine.ui.view.core.ViewCondition.Or;
import com.aether.engine.ui.view.core.ViewCondition.Perm;
import com.aether.engine.ui.view.core.ViewCondition.StringOp;
import com.aether.engine.ui.view.core.ViewCondition.Truthy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Package-private compile-time optimizer for {@link ViewCondition} performing static constant
 * folding, dead-branch elimination, clause deduplication, and cost-based shortest-path reordering
 * over pure {@code &&}/{@code ||} chains.
 */
final class ViewConditionOptimizer {

    private static final EvalContext STATIC_CTX = EvalContext.of(null);
    private static final Comparator<ViewCondition> BY_COST = Comparator.comparingInt(ViewConditionOptimizer::estimateCost);

    private ViewConditionOptimizer() {}

    static ViewCondition optimize(ViewCondition node) {
        return switch (node) {
            case Const c -> c;
            case Not(ViewCondition inner) -> optimizeNot(optimize(inner));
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
        };
    }

    private static ViewCondition foldIfStatic(boolean isStatic, ViewCondition node) {
        return isStatic ? constantOf(node.test(STATIC_CTX)) : node;
    }

    private static ViewCondition optimizeNot(ViewCondition inner) {
        if (inner instanceof Const(boolean value)) {
            return constantOf(!value);
        }
        if (inner instanceof Not(ViewCondition nested)) {
            return nested;
        }
        return new Not(inner);
    }

    private static ViewCondition optimizeChain(ViewCondition root, boolean isAnd) {
        List<ViewCondition> flat = new ArrayList<>(4);
        collectChain(root, isAnd, flat);
        List<ViewCondition> kept = new ArrayList<>(flat.size());
        boolean allPure = true;
        for (int i = 0, n = flat.size(); i < n; i++) {
            ViewCondition clause = optimize(flat.get(i));
            if (clause instanceof Const(boolean val)) {
                if (isAnd != val) {
                    return constantOf(!isAnd);
                }
                continue;
            }
            boolean pure = isPure(clause);
            if (!pure) {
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

    private static ViewCondition buildChain(List<ViewCondition> kept, boolean isAnd) {
        if (kept.size() == 2) {
            return isAnd ? new And(kept.get(0), kept.get(1)) : new Or(kept.get(0), kept.get(1));
        }
        return isAnd ? new All(kept) : new Any(kept);
    }

    private static void collectChain(ViewCondition node, boolean isAnd, List<ViewCondition> out) {
        if (isAnd && node instanceof And(ViewCondition l, ViewCondition r)) {
            collectChain(l, true, out);
            collectChain(r, true, out);
            return;
        }
        if (isAnd && node instanceof All(List<ViewCondition> clauses)) {
            for (int i = 0, n = clauses.size(); i < n; i++) {
                collectChain(clauses.get(i), true, out);
            }
            return;
        }
        if (!isAnd && node instanceof Or(ViewCondition l, ViewCondition r)) {
            collectChain(l, false, out);
            collectChain(r, false, out);
            return;
        }
        if (!isAnd && node instanceof Any(List<ViewCondition> clauses)) {
            for (int i = 0, n = clauses.size(); i < n; i++) {
                collectChain(clauses.get(i), false, out);
            }
            return;
        }
        out.add(node);
    }

    static boolean isPure(ViewCondition node) {
        return switch (node) {
            case MathTest m -> !m.expr().hasRandom();
            case Not(ViewCondition inner) -> isPure(inner);
            case And(ViewCondition l, ViewCondition r) -> isPure(l) && isPure(r);
            case Or(ViewCondition l, ViewCondition r) -> isPure(l) && isPure(r);
            case All(List<ViewCondition> list) -> allPure(list);
            case Any(List<ViewCondition> list) -> allPure(list);
            case Const _, Perm _, NumCheck _, Truthy _, Compare _, StringOp _ -> true;
        };
    }

    private static boolean allPure(List<ViewCondition> list) {
        for (int i = 0, n = list.size(); i < n; i++) {
            if (!isPure(list.get(i))) {
                return false;
            }
        }
        return true;
    }

    static int estimateCost(ViewCondition node) {
        return switch (node) {
            case Const _ -> 0;
            case Not(ViewCondition inner) -> estimateCost(inner);
            case NumCheck n -> 1 + textCost(n.expr());
            case Truthy t -> 1 + textCost(t.expr());
            case Compare c -> 1 + textCost(c.left()) + textCost(c.right());
            case StringOp s -> 2 + textCost(s.left()) + textCost(s.right());
            case MathTest m -> 1 + m.expr().activeParamCount() * 2 + m.expr().activePapiCount() * 10;
            case Perm p -> 5 + textCost(p.node());
            case And(ViewCondition l, ViewCondition r) -> estimateCost(l) + estimateCost(r);
            case Or(ViewCondition l, ViewCondition r) -> estimateCost(l) + estimateCost(r);
            case All(List<ViewCondition> list) -> sumCost(list);
            case Any(List<ViewCondition> list) -> sumCost(list);
        };
    }

    private static int textCost(CompiledRichText text) {
        return (text.hasParams() ? 2 : 0) + text.placeholderCount() * 10;
    }

    private static int sumCost(List<ViewCondition> list) {
        int total = 0;
        for (int i = 0, n = list.size(); i < n; i++) {
            total += estimateCost(list.get(i));
        }
        return total;
    }

    private static Const constantOf(boolean value) {
        return value ? ViewCondition.ALWAYS_TRUE : ViewCondition.ALWAYS_FALSE;
    }
}
