package com.aether.core.execution;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.execution.CompiledText.PlaceholderToken;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FormulaEngine;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure Java mathematical expression uniting {@link FormulaEngine}, {@code {param:-default}}
 * context slots, and {@code %ns_params%} placeholder tokens with lazy branch evaluation.
 */
@ThreadSafe
public final class CompiledMathExpr {

    private sealed interface Slot permits ParamSlot, PlaceholderSlot {}

    private record ParamSlot(String key, @Nullable String defaultValue) implements Slot {}

    private record PlaceholderSlot(PlaceholderToken token) implements Slot {}

    private final String raw;
    private final CompiledFormula formula;
    private final Slot[] slots;
    private final int activeParamCount;
    private final int activePlaceholderCount;
    private final boolean hasRand;

    private CompiledMathExpr(
            String raw,
            CompiledFormula formula,
            Slot[] slots,
            int activeParamCount,
            int activePlaceholderCount,
            boolean hasRand
    ) {
        this.raw = raw;
        this.formula = formula;
        this.slots = slots;
        this.activeParamCount = activeParamCount;
        this.activePlaceholderCount = activePlaceholderCount;
        this.hasRand = hasRand;
    }

    public static CompiledMathExpr compile(String expression) {
        return compile(expression, false);
    }

    public static CompiledMathExpr compileSafe(String expression) {
        return compile(expression, true);
    }

    public static CompiledMathExpr compile(String expression, boolean safeMath) {
        Objects.requireNonNull(expression, "expression");
        List<String> varNames = new ArrayList<>(4);
        List<Slot> slotList = new ArrayList<>(4);
        String afterParams = extractParamSlots(expression, varNames, slotList);
        List<PlaceholderToken> tokens = new ArrayList<>(4);
        String rewritten = CompiledText.extractFormulaPlaceholders(afterParams, varNames, tokens);
        for (int i = 0, n = tokens.size(); i < n; i++) {
            slotList.add(new PlaceholderSlot(tokens.get(i)));
        }
        CompiledFormula compiled = safeMath
                ? FormulaEngine.compileSafe(rewritten, varNames)
                : FormulaEngine.compile(rewritten, varNames);
        Slot[] slotArray = slotList.toArray(Slot[]::new);
        int params = 0;
        int placeholders = 0;
        for (String used : compiled.referencedVariables()) {
            int idx = compiled.variableIndex(used);
            if (idx >= 0 && idx < slotArray.length) {
                if (slotArray[idx] instanceof ParamSlot) {
                    params++;
                } else {
                    placeholders++;
                }
            }
        }
        return new CompiledMathExpr(expression, compiled, slotArray, params, placeholders, containsRandCall(rewritten));
    }

    public String raw() { return raw; }
    public CompiledFormula formula() { return formula; }
    public boolean isConstant() { return formula.isConstant(); }
    public double constantValue() { return formula.constantValue(); }
    public int activeParamCount() { return activeParamCount; }
    public int activePlaceholderCount() { return activePlaceholderCount; }
    public boolean hasRandom() { return hasRand; }

    public double evaluate(ExecutionContext ctx) {
        if (formula.isConstant()) {
            return formula.constantValue();
        }
        return formula.evaluateLazy(idx -> resolveSlot(slots[idx], ctx));
    }

    public boolean evaluateBoolean(ExecutionContext ctx) {
        double v = evaluate(ctx);
        return Double.isFinite(v) && v != 0.0D;
    }

    public String formatValue(ExecutionContext ctx) {
        double v = evaluate(ctx);
        if (!Double.isFinite(v) || v == 0.0D) {
            return "0";
        }
        if (v == Math.rint(v) && Math.abs(v) < 1.0e15D) {
            return Long.toString((long) v);
        }
        return Double.toString(v);
    }

    private static double resolveSlot(Slot slot, ExecutionContext ctx) {
        return switch (slot) {
            case ParamSlot p -> resolveParam(p, ctx);
            case PlaceholderSlot p -> ctx.resolvePlaceholderNumberOrNaN(p.token());
        };
    }

    private static double resolveParam(ParamSlot slot, ExecutionContext ctx) {
        String rawVal = ctx.resolveParam(slot.key());
        if (rawVal == null) {
            rawVal = slot.defaultValue();
        }
        if (rawVal == null || rawVal.isBlank()) {
            return Double.NaN;
        }
        Double parsed = ConditionExpr.parseFiniteDouble(rawVal.strip());
        return parsed != null ? parsed : Double.NaN;
    }

    private static String extractParamSlots(String expr, List<String> varNames, List<Slot> slots) {
        if (expr.indexOf('{') < 0) {
            return expr;
        }
        StringBuilder out = new StringBuilder(expr.length());
        Map<String, String> dedup = new LinkedHashMap<>();
        int i = 0;
        int len = expr.length();
        while (i < len) {
            int open = expr.indexOf('{', i);
            if (open < 0) {
                out.append(expr, i, len);
                break;
            }
            int close = expr.indexOf('}', open + 1);
            if (close < 0) {
                throw new IllegalArgumentException("Unclosed '{' in math expression at index " + open);
            }
            out.append(expr, i, open);
            out.append(registerParamSlot(expr.substring(open + 1, close), dedup, varNames, slots));
            i = close + 1;
        }
        return out.toString();
    }

    private static String registerParamSlot(
            String body, Map<String, String> dedup, List<String> varNames, List<Slot> slots
    ) {
        String existing = dedup.get(body);
        if (existing != null) {
            return existing;
        }
        int defIdx = body.indexOf(":-");
        String key = (defIdx > 0 ? body.substring(0, defIdx) : body).strip();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("Empty parameter reference '{}' in math expression");
        }
        String defVal = defIdx > 0 ? body.substring(defIdx + 2) : null;
        String synthetic = "__v" + varNames.size();
        varNames.add(synthetic);
        slots.add(new ParamSlot(key, defVal));
        dedup.put(body, synthetic);
        return synthetic;
    }

    private static boolean containsRandCall(String expr) {
        int idx = 0;
        int len = expr.length();
        while ((idx = expr.indexOf("rand", idx)) >= 0) {
            boolean leftBoundary = idx == 0 || !Character.isLetterOrDigit(expr.charAt(idx - 1));
            int after = idx + 4;
            while (after < len && Character.isWhitespace(expr.charAt(after))) {
                after++;
            }
            if (leftBoundary && after < len && expr.charAt(after) == '(') {
                return true;
            }
            idx += 4;
        }
        return false;
    }

    @Override
    public boolean equals(@Nullable Object obj) {
        return obj instanceof CompiledMathExpr other
                && formula.isSafeMath() == other.formula.isSafeMath()
                && raw.equals(other.raw);
    }

    @Override
    public int hashCode() {
        return Objects.hash(raw, formula.isSafeMath());
    }
}
