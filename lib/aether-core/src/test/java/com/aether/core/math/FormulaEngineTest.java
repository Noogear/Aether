package com.aether.core.math;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class FormulaEngineTest {

    @Test
    void respectsPrecedenceAssociativityUnaryAndScientificNotation() {
        assertEquals(14.0D, FormulaEngine.evaluate("2 + 3 * 4"), 1e-9);
        assertEquals(20.0D, FormulaEngine.evaluate("(2 + 3) * 4"), 1e-9);
        assertEquals(512.0D, FormulaEngine.evaluate("2 ^ 3 ^ 2"), 1e-9);
        assertEquals(-4.0D, FormulaEngine.evaluate("-2 ^ 2"), 1e-9);
        assertEquals(4.0D, FormulaEngine.evaluate("(-2) ^ 2"), 1e-9);
        assertEquals(0.125D, FormulaEngine.evaluate("2 ^ -3"), 1e-9);
        assertEquals(2.0D, FormulaEngine.evaluate("17 % 5"), 1e-9);
        assertEquals(150.0D, FormulaEngine.evaluate("1.5e2"), 1e-9);
        assertEquals(Math.PI * 2.0D, FormulaEngine.evaluate("2 * pi"), 1e-9);
        assertEquals(Math.PI * 2.0D, FormulaEngine.evaluate("TAU"), 1e-9);
        assertEquals(Math.PI * 2.0D, FormulaEngine.evaluate("tau"), 1e-9);
        assertEquals(Math.E, FormulaEngine.evaluate("e"), 1e-9);
        assertEquals(0.5D, FormulaEngine.evaluate("smoothstep(0.5)"), 1e-9);
        assertEquals(0.0D, FormulaEngine.evaluate("smoothstep(-1.0)"), 1e-9);
        assertEquals(1.0D, FormulaEngine.evaluate("smoothstep(2.0)"), 1e-9);
        assertEquals(0.15625D, FormulaEngine.evaluate("smoothstep(0.25)"), 1e-9);
        assertEquals(0.5D, FormulaEngine.evaluate("smoothstep(10, 20, 15)"), 1e-9);
        assertEquals(1.0D, FormulaEngine.evaluate("smoothstep(5, 5, 5)"), 1e-9);
        assertEquals(0.0D, FormulaEngine.evaluate("smoothstep(5, 5, 4.9)"), 1e-9);
        assertEquals(15.0D, FormulaEngine.evaluate("lerp(10, 20, 0.5)"), 1e-9);
        assertEquals(3.0D, FormulaEngine.evaluate("round(2.5)"), 1e-9);
        assertEquals(2.0D, FormulaEngine.evaluate("round(1.5)"), 1e-9);
    }

    @Test
    void evaluatesBuiltInFunctionsAndFixedVariableIndices() {
        CompiledFormula scaling = FormulaEngine.compile(
                "clamp(round(base * (1.25 ^ (level - 1))), min_cap, max_cap)",
                List.of("level", "base", "min_cap", "max_cap")
        );
        assertEquals(List.of("level", "base", "min_cap", "max_cap"), scaling.variableNames());
        assertEquals(0, scaling.variableIndex("level"));
        assertEquals(100.0D, scaling.evaluate(1.0D, 100.0D, 50.0D, 500.0D), 1e-9);
        assertEquals(156.0D, scaling.evaluate(3.0D, 100.0D, 50.0D, 500.0D), 1e-9);
        assertEquals(500.0D, scaling.evaluate(20.0D, 100.0D, 50.0D, 500.0D), 1e-9);
        assertEquals(50.0D, scaling.evaluate(1.0D, 10.0D, 50.0D, 500.0D), 1e-9);

        CompiledFormula funcs = FormulaEngine.compile(
                "abs(-x) + floor(2.9) + ceil(2.1) + sqrt(16) + log(2, 8) + min(9, 4) + max(1, 3) + pow(2, 3)"
        );
        // 5 + 2 + 3 + 4 + 3 + 4 + 3 + 8 = 32
        assertEquals(32.0D, funcs.evaluate(5.0D), 1e-9);
        assertEquals(32.0D, funcs.evaluate(Map.of("x", 5.0D)), 1e-9);
        assertEquals(32.0D, funcs.evaluate(name -> "x".equals(name) ? 5.0D : 0.0D), 1e-9);

        // Fixed-arity overloads, pet motion formula (TAU + smoothstep + lerp), and constant folding
        assertEquals(14.0D, FormulaEngine.compile("2 + 3 * 4").evaluateConstant(), 1e-9);
        assertEquals(11.0D, FormulaEngine.compile("a * 2 + b").evaluate(4.0D, 3.0D), 1e-9);
        assertEquals(10.0D, FormulaEngine.compile("clamp(x, lo, hi)").evaluate(25.0D, 1.0D, 10.0D), 1e-9);
        CompiledFormula vortex = FormulaEngine.compile(
                "cos(p * TAU * 2) * lerp(0.1, 0.5, smoothstep(env))", List.of("t", "p", "env")
        );
        assertEquals(0.3D, vortex.evaluate(12.0D, 0.5D, 0.5D), 1e-9);
        CompiledFormula smooth3 = FormulaEngine.compile("smoothstep(a, b, x)", List.of("a", "b", "x"));
        assertEquals(0.84375D, smooth3.evaluate(0.0D, 4.0D, 3.0D), 1e-9);
        CompiledFormula deep = FormulaEngine.compile("v1 + (v2 + (v3 + (v4 + (v5 + (v6 + (v7 + v8))))))");
        assertEquals(36.0D, deep.evaluateInto(new double[]{1, 2, 3, 4, 5, 6, 7, 8}, new double[deep.maxStackDepth()]), 1e-9);
    }

    @Test
    void rejectsMalformedExpressionsAndWrongArity() {
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile("(".repeat(80) + "1" + ")".repeat(80)));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile(""));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile("   "));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile("(1 + 2"));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile("1 + 2)"));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile("unknown_fn(1)"));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile("clamp(1, 2)"));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile("smoothstep(1, 2)"));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile("lerp(1, 2)"));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.compile("min(1, 2, 3)"));

        CompiledFormula twoVars = FormulaEngine.compile("a + b");
        assertThrows(IllegalArgumentException.class, () -> twoVars.evaluate(1.0D));
        assertThrows(IllegalArgumentException.class, () -> FormulaEngine.evaluate("x + 1"));
    }
}
