package com.aether.core.math;

import com.aether.core.math.FormulaNode.Binary;
import com.aether.core.math.FormulaNode.Lit;
import com.aether.core.math.FormulaNode.Unary;
import com.aether.core.math.FormulaNode.UnaryOp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Package-private algebraic simplification helpers for {@link FormulaSimplifier}:
 * additive/multiplicative flattening, like-term and power merging, scalar distribution,
 * and bound-function coalescing.
 */
final class FormulaAlgebra {

    private static final int MAX_DISTRIBUTE_TERMS = 4;

    private static final class TermAcc {
        final FormulaNode base;
        double coeff;

        TermAcc(FormulaNode base, double coeff) {
            this.base = base;
            this.coeff = coeff;
        }
    }

    private static final class FactorAcc {
        final FormulaNode base;
        double exponent;

        FactorAcc(FormulaNode base, double exponent) {
            this.base = base;
            this.exponent = exponent;
        }
    }

    private FormulaAlgebra() {}

    static FormulaNode simplifySum(FormulaNode root, boolean safeMath) {
        return collectAndBuildSum(root, 1.0D, safeMath);
    }

    private static FormulaNode collectAndBuildSum(FormulaNode root, double scale, boolean safeMath) {
        double[] constSum = {0.0D};
        int[] impureSeq = {0};
        Map<String, TermAcc> terms = new LinkedHashMap<>();
        collectSumTerms(root, scale, safeMath, constSum, impureSeq, terms);
        return buildSum(terms, constSum[0]);
    }

    private static void collectSumTerms(
            FormulaNode node, double sign, boolean safeMath,
            double[] constSum, int[] impureSeq, Map<String, TermAcc> terms
    ) {
        switch (node) {
            case Lit(double v) -> constSum[0] += sign * v;
            case Unary(FormulaNode inner, UnaryOp op) when op == UnaryOp.NEG ->
                    collectSumTerms(inner, -sign, safeMath, constSum, impureSeq, terms);
            case Binary(FormulaNode l, FormulaNode r, FormulaOp op) when op == FormulaOp.ADD -> {
                collectSumTerms(l, sign, safeMath, constSum, impureSeq, terms);
                collectSumTerms(r, sign, safeMath, constSum, impureSeq, terms);
            }
            case Binary(FormulaNode l, FormulaNode r, FormulaOp op) when op == FormulaOp.SUB -> {
                collectSumTerms(l, sign, safeMath, constSum, impureSeq, terms);
                collectSumTerms(r, -sign, safeMath, constSum, impureSeq, terms);
            }
            default -> addSimplifiedSumTerm(node, sign, safeMath, constSum, impureSeq, terms);
        }
    }

    private static void addSimplifiedSumTerm(
            FormulaNode node, double sign, boolean safeMath,
            double[] constSum, int[] impureSeq, Map<String, TermAcc> terms
    ) {
        FormulaNode simp = FormulaSimplifier.simplify(node, safeMath);
        if (simp instanceof Lit(double v)) {
            constSum[0] += sign * v;
            return;
        }
        if (simp instanceof Binary(FormulaNode l, FormulaNode r, FormulaOp op)
                && (op == FormulaOp.ADD || op == FormulaOp.SUB)) {
            collectSumTerms(l, sign, safeMath, constSum, impureSeq, terms);
            collectSumTerms(r, op == FormulaOp.SUB ? -sign : sign, safeMath, constSum, impureSeq, terms);
            return;
        }
        recordScaledTerm(extractTerm(simp, sign), impureSeq, terms);
    }

    private static TermAcc extractTerm(FormulaNode simp, double sign) {
        double coeff = sign;
        FormulaNode base = simp;
        if (base instanceof Unary(FormulaNode inner, UnaryOp op) && op == UnaryOp.NEG) {
            coeff = -coeff;
            base = inner;
        }
        if (base instanceof Binary(Lit(double c), FormulaNode rhs, FormulaOp op) && op == FormulaOp.MUL) {
            return new TermAcc(rhs, coeff * c);
        }
        if (base instanceof Binary(FormulaNode lhs, Lit(double c), FormulaOp op) && op == FormulaOp.MUL) {
            return new TermAcc(lhs, coeff * c);
        }
        return new TermAcc(base, coeff);
    }

    private static void recordScaledTerm(TermAcc term, int[] impureSeq, Map<String, TermAcc> terms) {
        if (!FormulaNode.isPure(term.base)) {
            terms.put("!impure#" + (impureSeq[0]++), term);
            return;
        }
        String key = FormulaNode.structuralKey(term.base);
        TermAcc existing = terms.get(key);
        if (existing != null) {
            existing.coeff += term.coeff;
        } else {
            terms.put(key, term);
        }
    }

    private static FormulaNode buildSum(Map<String, TermAcc> terms, double rawConst) {
        List<FormulaNode> parts = new ArrayList<>(terms.size() + 1);
        for (TermAcc acc : terms.values()) {
            if (acc.coeff == 0.0D && FormulaNode.isPure(acc.base)) {
                continue;
            }
            parts.add(scaleTerm(acc.coeff, acc.base));
        }
        double cs = rawConst == 0.0D ? 0.0D : rawConst;
        if (parts.isEmpty()) {
            return new Lit(cs);
        }
        FormulaNode result = parts.getFirst();
        for (int i = 1, n = parts.size(); i < n; i++) {
            result = new Binary(result, parts.get(i), FormulaOp.ADD);
        }
        return cs != 0.0D ? new Binary(result, new Lit(cs), FormulaOp.ADD) : result;
    }

    static FormulaNode scaleTerm(double coeff, FormulaNode base) {
        if (coeff == 1.0D) {
            return base;
        }
        if (coeff == -1.0D) {
            return new Unary(base, UnaryOp.NEG);
        }
        return new Binary(new Lit(coeff), base, FormulaOp.MUL);
    }

    static FormulaNode simplifyProduct(FormulaNode root, boolean safeMath) {
        double[] constFactor = {1.0D};
        boolean[] safeDivZero = {false};
        List<FormulaNode> num = new ArrayList<>();
        List<FormulaNode> den = new ArrayList<>();
        collectProductFactors(root, false, safeMath, constFactor, safeDivZero, num, den);
        boolean allPure = areAllPure(num) && areAllPure(den);
        if (allPure && (safeDivZero[0] || (constFactor[0] == 0.0D && den.isEmpty()))) {
            return new Lit(0.0D);
        }
        List<FormulaNode> rebuiltNum = mergeNumeratorPowers(num);
        double cf = constFactor[0] == 0.0D ? 0.0D : constFactor[0];
        if (den.isEmpty() && rebuiltNum.size() == 1 && cf != 1.0D && canDistribute(rebuiltNum.getFirst())) {
            return collectAndBuildSum(rebuiltNum.getFirst(), cf, safeMath);
        }
        return assembleProduct(cf, rebuiltNum, den);
    }

    private static void collectProductFactors(
            FormulaNode node, boolean inverted, boolean safeMath,
            double[] constFactor, boolean[] safeDivZero, List<FormulaNode> num, List<FormulaNode> den
    ) {
        switch (node) {
            case Lit(double v) -> applyConstFactor(v, inverted, safeMath, constFactor, safeDivZero, den);
            case Unary(FormulaNode inner, UnaryOp op) when op == UnaryOp.NEG -> {
                constFactor[0] = -constFactor[0];
                collectProductFactors(inner, inverted, safeMath, constFactor, safeDivZero, num, den);
            }
            case Binary(FormulaNode l, FormulaNode r, FormulaOp op) when op == FormulaOp.MUL -> {
                collectProductFactors(l, inverted, safeMath, constFactor, safeDivZero, num, den);
                collectProductFactors(r, inverted, safeMath, constFactor, safeDivZero, num, den);
            }
            case Binary(FormulaNode l, FormulaNode r, FormulaOp op) when op == FormulaOp.DIV -> {
                collectProductFactors(l, inverted, safeMath, constFactor, safeDivZero, num, den);
                collectProductFactors(r, !inverted, safeMath, constFactor, safeDivZero, num, den);
            }
            default -> addSimplifiedFactor(node, inverted, safeMath, constFactor, safeDivZero, num, den);
        }
    }

    private static void addSimplifiedFactor(
            FormulaNode node, boolean inverted, boolean safeMath,
            double[] constFactor, boolean[] safeDivZero, List<FormulaNode> num, List<FormulaNode> den
    ) {
        FormulaNode simp = FormulaSimplifier.simplify(node, safeMath);
        if (simp instanceof Lit(double v)) {
            applyConstFactor(v, inverted, safeMath, constFactor, safeDivZero, den);
        } else if (simp instanceof Binary(FormulaNode l, FormulaNode r, FormulaOp op)
                && (op == FormulaOp.MUL || op == FormulaOp.DIV)) {
            collectProductFactors(l, inverted, safeMath, constFactor, safeDivZero, num, den);
            collectProductFactors(r, op == FormulaOp.DIV ? !inverted : inverted, safeMath, constFactor, safeDivZero, num, den);
        } else if (inverted) {
            den.add(simp);
        } else {
            num.add(simp);
        }
    }

    private static void applyConstFactor(
            double v, boolean inverted, boolean safeMath,
            double[] constFactor, boolean[] safeDivZero, List<FormulaNode> den
    ) {
        if (!inverted) {
            constFactor[0] *= v;
            return;
        }
        if (safeMath && Math.abs(v) < 1.0e-12D) {
            safeDivZero[0] = true;
            return;
        }
        double inv = 1.0D / v;
        if (v != 0.0D && Double.isFinite(inv)) {
            constFactor[0] *= inv;
        } else {
            den.add(new Lit(v));
        }
    }

    private static List<FormulaNode> mergeNumeratorPowers(List<FormulaNode> num) {
        Map<String, FactorAcc> merged = new LinkedHashMap<>();
        int impureIdx = 0;
        for (int i = 0, n = num.size(); i < n; i++) {
            FormulaNode factor = num.get(i);
            if (!FormulaNode.isPure(factor)) {
                merged.put("!imp#" + (impureIdx++), new FactorAcc(factor, 1.0D));
                continue;
            }
            FormulaNode base = factor;
            double exp = 1.0D;
            if (factor instanceof Binary(FormulaNode inner, Lit(double e), FormulaOp op)
                    && op == FormulaOp.POW && isIntLiteral(e)) {
                base = inner;
                exp = e;
            }
            String key = FormulaNode.structuralKey(base);
            FactorAcc existing = merged.get(key);
            if (existing != null) {
                existing.exponent += exp;
            } else {
                merged.put(key, new FactorAcc(base, exp));
            }
        }
        List<FormulaNode> out = new ArrayList<>(merged.size());
        for (FactorAcc acc : merged.values()) {
            if (acc.exponent == 0.0D) {
                continue;
            }
            out.add(acc.exponent == 1.0D ? acc.base : new Binary(acc.base, new Lit(acc.exponent), FormulaOp.POW));
        }
        return out;
    }

    private static FormulaNode assembleProduct(double cf, List<FormulaNode> num, List<FormulaNode> den) {
        if (num.isEmpty() && den.isEmpty()) {
            return new Lit(cf);
        }
        FormulaNode result;
        if (num.isEmpty()) {
            result = new Lit(cf);
        } else {
            FormulaNode prod = num.getFirst();
            for (int i = 1, n = num.size(); i < n; i++) {
                prod = new Binary(prod, num.get(i), FormulaOp.MUL);
            }
            result = scaleTerm(cf, prod);
        }
        for (int i = 0, n = den.size(); i < n; i++) {
            result = new Binary(result, den.get(i), FormulaOp.DIV);
        }
        return result;
    }

    static boolean isIntLiteral(double v) {
        return Double.isFinite(v) && v == Math.rint(v);
    }

    private static boolean areAllPure(List<FormulaNode> nodes) {
        for (int i = 0, n = nodes.size(); i < n; i++) {
            if (!FormulaNode.isPure(nodes.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean canDistribute(FormulaNode node) {
        return node instanceof Binary(FormulaNode _, FormulaNode _, FormulaOp op)
                && (op == FormulaOp.ADD || op == FormulaOp.SUB)
                && countSumTerms(node) <= MAX_DISTRIBUTE_TERMS;
    }

    private static int countSumTerms(FormulaNode node) {
        if (node instanceof Binary(FormulaNode l, FormulaNode r, FormulaOp op)
                && (op == FormulaOp.ADD || op == FormulaOp.SUB)) {
            return countSumTerms(l) + countSumTerms(r);
        }
        return 1;
    }
}
