package com.aether.core.math;

import it.unimi.dsi.fastutil.objects.Object2IntMap;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Sealed AST for {@link FormulaEngine} supporting algebraic canonicalization,
 * purity checks, cost-based clause ordering, and bytecode code generation.
 */
sealed interface FormulaNode permits
        FormulaNode.Lit,
        FormulaNode.Var,
        FormulaNode.Unary,
        FormulaNode.Binary,
        FormulaNode.Call,
        FormulaNode.Ternary {

    enum UnaryOp { NEG, NOT }

    record Lit(double value) implements FormulaNode {}

    record Var(String name, int index, double defaultVal) implements FormulaNode {
        Var(String name) {
            this(name, -1, Double.NaN);
        }

        Var(String name, double defaultVal) {
            this(name, -1, defaultVal);
        }

        boolean hasDefault() {
            return !Double.isNaN(defaultVal);
        }
    }

    record Unary(FormulaNode operand, UnaryOp op) implements FormulaNode {}

    record Binary(FormulaNode left, FormulaNode right, FormulaOp op) implements FormulaNode {}

    record Call(FormulaFn fn, List<FormulaNode> args) implements FormulaNode {}

    record Ternary(FormulaNode cond, FormulaNode trueExpr, FormulaNode falseExpr) implements FormulaNode {}

    static boolean isPure(FormulaNode node) {
        return switch (node) {
            case Lit _, Var _ -> true;
            case Unary u -> isPure(u.operand());
            case Binary b -> isPure(b.left()) && isPure(b.right());
            case Call c -> c.fn().isFoldable() && allPure(c.args());
            case Ternary t -> isPure(t.cond()) && isPure(t.trueExpr()) && isPure(t.falseExpr());
        };
    }

    private static boolean allPure(List<FormulaNode> nodes) {
        for (int i = 0, n = nodes.size(); i < n; i++) {
            if (!isPure(nodes.get(i))) {
                return false;
            }
        }
        return true;
    }

    static boolean hasBranch(FormulaNode node) {
        return switch (node) {
            case Lit _, Var _ -> false;
            case Unary u -> hasBranch(u.operand());
            case Binary b -> b.op().isLogical() || hasBranch(b.left()) || hasBranch(b.right());
            case Call c -> anyBranch(c.args());
            case Ternary _ -> true;
        };
    }

    private static boolean anyBranch(List<FormulaNode> nodes) {
        for (int i = 0, n = nodes.size(); i < n; i++) {
            if (hasBranch(nodes.get(i))) {
                return true;
            }
        }
        return false;
    }

    static int estimateCost(FormulaNode node) {
        return switch (node) {
            case Lit _ -> 0;
            case Var _ -> 2;
            case Unary u -> 1 + estimateCost(u.operand());
            case Binary b -> opCost(b.op()) + estimateCost(b.left()) + estimateCost(b.right());
            case Call c -> c.fn().cost() + sumCost(c.args());
            case Ternary t -> 2 + estimateCost(t.cond()) + Math.max(estimateCost(t.trueExpr()), estimateCost(t.falseExpr()));
        };
    }

    private static int opCost(FormulaOp op) {
        if (op == FormulaOp.DIV || op == FormulaOp.MOD) {
            return 5;
        }
        return op == FormulaOp.POW ? 12 : 1;
    }

    private static int sumCost(List<FormulaNode> nodes) {
        int total = 0;
        for (int i = 0, n = nodes.size(); i < n; i++) {
            total += estimateCost(nodes.get(i));
        }
        return total;
    }

    static List<String> collectVarNames(FormulaNode root) {
        List<String> out = new ArrayList<>();
        collectVarsInto(root, out);
        return out;
    }

    private static void collectVarsInto(FormulaNode node, List<String> out) {
        switch (node) {
            case Lit _ -> {}
            case Var v -> out.add(v.name());
            case Unary u -> collectVarsInto(u.operand(), out);
            case Binary b -> {
                collectVarsInto(b.left(), out);
                collectVarsInto(b.right(), out);
            }
            case Call c -> {
                for (int i = 0, n = c.args().size(); i < n; i++) {
                    collectVarsInto(c.args().get(i), out);
                }
            }
            case Ternary t -> {
                collectVarsInto(t.cond(), out);
                collectVarsInto(t.trueExpr(), out);
                collectVarsInto(t.falseExpr(), out);
            }
        }
    }

    static int[] countUsages(FormulaNode root, int varCount) {
        int[] counts = new int[varCount];
        countUsagesInto(root, counts);
        return counts;
    }

    private static void countUsagesInto(FormulaNode node, int[] counts) {
        switch (node) {
            case Lit _ -> {}
            case Var v -> {
                if (v.index() >= 0 && v.index() < counts.length) {
                    counts[v.index()]++;
                }
            }
            case Unary u -> countUsagesInto(u.operand(), counts);
            case Binary b -> {
                countUsagesInto(b.left(), counts);
                countUsagesInto(b.right(), counts);
            }
            case Call c -> {
                for (int i = 0, n = c.args().size(); i < n; i++) {
                    countUsagesInto(c.args().get(i), counts);
                }
            }
            case Ternary t -> {
                countUsagesInto(t.cond(), counts);
                countUsagesInto(t.trueExpr(), counts);
                countUsagesInto(t.falseExpr(), counts);
            }
        }
    }

    static int maxVarIndex(FormulaNode node) {
        return switch (node) {
            case Lit _ -> -1;
            case Var v -> v.index();
            case Unary u -> maxVarIndex(u.operand());
            case Binary b -> Math.max(maxVarIndex(b.left()), maxVarIndex(b.right()));
            case Call c -> maxArgIndex(c.args());
            case Ternary t -> Math.max(maxVarIndex(t.cond()), Math.max(maxVarIndex(t.trueExpr()), maxVarIndex(t.falseExpr())));
        };
    }

    private static int maxArgIndex(List<FormulaNode> args) {
        int max = -1;
        for (int i = 0, n = args.size(); i < n; i++) {
            max = Math.max(max, maxVarIndex(args.get(i)));
        }
        return max;
    }

    static FormulaNode bindIndices(FormulaNode node, Object2IntMap<String> indexMap) {
        return switch (node) {
            case Lit lit -> lit;
            case Var v -> bindVar(v, indexMap);
            case Unary u -> new Unary(bindIndices(u.operand(), indexMap), u.op());
            case Binary b -> new Binary(bindIndices(b.left(), indexMap), bindIndices(b.right(), indexMap), b.op());
            case Call c -> new Call(c.fn(), mapNodes(c.args(), n -> bindIndices(n, indexMap)));
            case Ternary t -> new Ternary(
                    bindIndices(t.cond(), indexMap),
                    bindIndices(t.trueExpr(), indexMap),
                    bindIndices(t.falseExpr(), indexMap)
            );
        };
    }

    private static Var bindVar(Var v, Object2IntMap<String> indexMap) {
        int idx = indexMap.getInt(v.name());
        if (idx < 0) {
            throw new IllegalArgumentException("Unknown variable in expression: " + v.name());
        }
        return new Var(v.name(), idx, v.defaultVal());
    }

    static FormulaNode substitute(FormulaNode node, Map<String, Double> constants) {
        return switch (node) {
            case Lit lit -> lit;
            case Var v -> substituteVar(v, constants);
            case Unary u -> new Unary(substitute(u.operand(), constants), u.op());
            case Binary b -> new Binary(substitute(b.left(), constants), substitute(b.right(), constants), b.op());
            case Call c -> new Call(c.fn(), mapNodes(c.args(), n -> substitute(n, constants)));
            case Ternary t -> new Ternary(
                    substitute(t.cond(), constants),
                    substitute(t.trueExpr(), constants),
                    substitute(t.falseExpr(), constants)
            );
        };
    }

    private static FormulaNode substituteVar(Var v, Map<String, Double> constants) {
        Double val = constants.get(v.name());
        if (val == null) {
            return v;
        }
        double resolved = (Double.isNaN(val) && v.hasDefault()) ? v.defaultVal() : val;
        return new Lit(resolved == 0.0D ? 0.0D : resolved);
    }

    private static List<FormulaNode> mapNodes(List<FormulaNode> src, java.util.function.UnaryOperator<FormulaNode> fn) {
        List<FormulaNode> out = new ArrayList<>(src.size());
        for (int i = 0, n = src.size(); i < n; i++) {
            out.add(fn.apply(src.get(i)));
        }
        return out;
    }

    static String structuralKey(FormulaNode node) {
        StringBuilder sb = new StringBuilder(32);
        appendKey(node, sb);
        return sb.toString();
    }

    private static void appendKey(FormulaNode node, StringBuilder sb) {
        switch (node) {
            case Lit(double v) -> sb.append('#').append(Double.doubleToLongBits(v == 0.0D ? 0.0D : v));
            case Var v -> appendVarKey(v, sb);
            case Unary u -> {
                sb.append(u.op() == UnaryOp.NEG ? "(-" : "(!");
                appendKey(u.operand(), sb);
                sb.append(')');
            }
            case Binary b -> {
                sb.append('(').append(b.op().ordinal()).append(' ');
                appendKey(b.left(), sb);
                sb.append(' ');
                appendKey(b.right(), sb);
                sb.append(')');
            }
            case Call c -> appendCallKey(c, sb);
            case Ternary t -> {
                sb.append('?');
                appendKey(t.cond(), sb);
                sb.append(':');
                appendKey(t.trueExpr(), sb);
                sb.append(':');
                appendKey(t.falseExpr(), sb);
            }
        }
    }

    private static void appendVarKey(Var v, StringBuilder sb) {
        sb.append('$').append(v.name());
        if (v.hasDefault()) {
            sb.append(':').append(Double.doubleToLongBits(v.defaultVal()));
        }
    }

    private static void appendCallKey(Call c, StringBuilder sb) {
        sb.append(c.fn().ordinal()).append('(');
        for (int i = 0, n = c.args().size(); i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            appendKey(c.args().get(i), sb);
        }
        sb.append(')');
    }
}
