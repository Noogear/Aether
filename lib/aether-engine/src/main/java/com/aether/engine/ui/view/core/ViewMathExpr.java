package com.aether.engine.ui.view.core;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FormulaEngine;
import com.aether.engine.text.CompiledPlaceholderTemplate;
import com.aether.engine.text.CompiledPlaceholderTemplate.CompiledToken;
import com.aether.engine.text.TextParams;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pre-compiled view mathematical expression uniting {@link FormulaEngine}, {@code {param:-default}}
 * {@link TextParams} slots, and pinned {@code %ns_params%} placeholders with lazy short-circuit evaluation.
 */
@ThreadSafe
public final class ViewMathExpr {

    private sealed interface Slot permits ParamSlot, PapiSlot {}

    private record ParamSlot(String key, @Nullable String defaultValue) implements Slot {}

    private record PapiSlot(CompiledToken token) implements Slot {}

    private final String raw;
    private final CompiledFormula formula;
    private final Slot[] slots;
    private final int activeParamCount;
    private final int activePapiCount;
    private final boolean hasRand;

    private ViewMathExpr(
            String raw,
            CompiledFormula formula,
            Slot[] slots,
            int activeParamCount,
            int activePapiCount,
            boolean hasRand
    ) {
        this.raw = raw;
        this.formula = formula;
        this.slots = slots;
        this.activeParamCount = activeParamCount;
        this.activePapiCount = activePapiCount;
        this.hasRand = hasRand;
    }

    /** Compiles a view math expression in IEEE-754 mode (NaN propagates cleanly for ordering checks). */
    public static ViewMathExpr compile(String expression) {
        return compile(expression, false);
    }

    /** Compiles a view math expression in NaN-safe mode (division by near-zero yields {@code 0.0}). */
    public static ViewMathExpr compileSafe(String expression) {
        return compile(expression, true);
    }

    /** Compiles a view math expression mixing {@code {param}} and {@code %papi%} slots into {@link CompiledFormula}. */
    public static ViewMathExpr compile(String expression, boolean safeMath) {
        Objects.requireNonNull(expression, "expression");
        List<String> varNames = new ArrayList<>(4);
        List<Slot> slotList = new ArrayList<>(4);
        String afterParams = extractParamSlots(expression, varNames, slotList);
        CompiledPlaceholderTemplate.FormulaBinding papiBinding = CompiledPlaceholderTemplate.compileForFormula(afterParams);
        for (int i = 0, n = papiBinding.variableNames().size(); i < n; i++) {
            varNames.add(papiBinding.variableNames().get(i));
            slotList.add(new PapiSlot(papiBinding.tokens().get(i)));
        }
        String rewritten = papiBinding.rewrittenExpression();
        CompiledFormula compiled = safeMath
                ? FormulaEngine.compileSafe(rewritten, varNames)
                : FormulaEngine.compile(rewritten, varNames);
        Slot[] slotArray = slotList.toArray(Slot[]::new);
        int params = 0;
        int papis = 0;
        for (String used : compiled.referencedVariables()) {
            int idx = compiled.variableIndex(used);
            if (idx >= 0 && idx < slotArray.length) {
                if (slotArray[idx] instanceof ParamSlot) {
                    params++;
                } else {
                    papis++;
                }
            }
        }
        boolean rand = containsRandCall(rewritten);
        return new ViewMathExpr(expression, compiled, slotArray, params, papis, rand);
    }

    public String raw() { return raw; }
    public CompiledFormula formula() { return formula; }
    public boolean isConstant() { return formula.isConstant(); }
    public double constantValue() { return formula.constantValue(); }
    public int activeParamCount() { return activeParamCount; }
    public int activePapiCount() { return activePapiCount; }
    public boolean hasRandom() { return hasRand; }

    /** Evaluates this expression lazily against {@code ctx}; unreached branches never read their slots. */
    public double evaluate(ViewCondition.EvalContext ctx) {
        if (formula.isConstant()) {
            return formula.constantValue();
        }
        return formula.evaluateLazy(idx -> resolveSlot(slots[idx], ctx));
    }

    /** Evaluates this expression as a NaN-safe boolean ({@code finite && != 0.0}). */
    public boolean evaluateBoolean(ViewCondition.EvalContext ctx) {
        double v = evaluate(ctx);
        return Double.isFinite(v) && v != 0.0D;
    }

    /** Evaluates and formats the numeric result for declarative {@code set:} view variables. */
    public String formatValue(ViewCondition.EvalContext ctx) {
        double v = evaluate(ctx);
        if (!Double.isFinite(v)) {
            return "0";
        }
        if (v == 0.0D) {
            return "0";
        }
        if (v == Math.rint(v) && Math.abs(v) < 1.0e15D) {
            return Long.toString((long) v);
        }
        return Double.toString(v);
    }

    private static double resolveSlot(Slot slot, ViewCondition.EvalContext ctx) {
        return switch (slot) {
            case ParamSlot p -> resolveParam(p, ctx.params());
            case PapiSlot p -> resolvePapi(p.token(), ctx);
        };
    }

    private static double resolveParam(ParamSlot slot, @Nullable TextParams params) {
        String rawVal = params != null ? params.string(slot.key()) : null;
        if (rawVal == null) {
            rawVal = slot.defaultValue();
        }
        if (rawVal == null || rawVal.isBlank()) {
            return Double.NaN;
        }
        Double parsed = ViewCondition.parseFiniteDouble(rawVal.strip());
        return parsed != null ? parsed : Double.NaN;
    }

    private static double resolvePapi(CompiledToken token, ViewCondition.EvalContext ctx) {
        if (ctx.placeholders() == null) {
            String def = token.defaultValue();
            if (def == null || def.isBlank()) {
                return Double.NaN;
            }
            Double parsed = ViewCondition.parseFiniteDouble(def.strip());
            return parsed != null ? parsed : Double.NaN;
        }
        return token.resolveNumberOrNaN(ctx.placeholders(), ctx.viewer(), ctx.viewer());
    }

    private static String extractParamSlots(String expr, List<String> varNames, List<Slot> slots) {
        if (expr.indexOf('{') < 0) {
            return expr;
        }
        StringBuilder out = new StringBuilder(expr.length());
        Map<String, String> dedup = new LinkedHashMap<>();
        int len = expr.length();
        int i = 0;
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
            String body = expr.substring(open + 1, close);
            out.append(registerParamSlot(body, dedup, varNames, slots));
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
    public boolean equals(Object obj) {
        return obj instanceof ViewMathExpr other
                && formula.isSafeMath() == other.formula.isSafeMath()
                && raw.equals(other.raw);
    }

    @Override
    public int hashCode() {
        return Objects.hash(raw, formula.isSafeMath());
    }
}
