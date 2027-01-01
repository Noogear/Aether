package com.aether.core.math;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class FormulaPrebakeAndBinderTest {

    @Test
    void algebraicSimplificationAndTieredPrebakingAvoidHiddenClasses() {
        FormulaEngine.clearCache();
        int shapesBefore = FormulaEngine.shapeCacheSize();

        CompiledFormula folded = FormulaEngine.compile("2 + 3 * 4 + (5 - 5)");
        assertEquals(CompiledFormula.Tier.CONSTANT, folded.tier());
        assertTrue(folded.isConstant());
        assertEquals(14.0D, folded.evaluateConstant(), 1e-9D);

        CompiledFormula direct = FormulaEngine.compile("x * 1 + 0");
        assertEquals(CompiledFormula.Tier.DIRECT_VAR, direct.tier());
        assertEquals(42.0D, direct.evaluate(42.0D), 1e-9D);

        CompiledFormula linear = FormulaEngine.compile("100 * (1 + level * 0.05) + level * 2 - 20");
        assertEquals(CompiledFormula.Tier.AFFINE, linear.tier());
        assertEquals(150.0D, linear.evaluate(10.0D), 1e-9D);

        CompiledFormula clamped = FormulaEngine.compile("max(min(x * 2 + 10, 100), 20)");
        assertEquals(CompiledFormula.Tier.AFFINE, clamped.tier());
        assertEquals(20.0D, clamped.evaluate(0.0D), 1e-9D);
        assertEquals(50.0D, clamped.evaluate(20.0D), 1e-9D);
        assertEquals(100.0D, clamped.evaluate(90.0D), 1e-9D);

        CompiledFormula affine2 = FormulaEngine.compile("a * 2 + b * 3 + 5");
        assertEquals(CompiledFormula.Tier.AFFINE, affine2.tier());
        assertEquals(22.0D, affine2.evaluate(4.0D, 3.0D), 1e-9D);

        // Constants and linear/clamped-linear forms must define ZERO hidden shape classes
        assertEquals(shapesBefore, FormulaEngine.shapeCacheSize());

        // Constant lifting shares 1 hidden shape across 25 distinct non-trivial constant bindings
        for (int i = 30; i <= 54; i++) {
            CompiledFormula curved = FormulaEngine.compile(i + " * (1 + level * 0.05) + sqrt(level) * " + (i * 0.5));
            assertEquals(CompiledFormula.Tier.COMPILED, curved.tier());
            double expected = i * (1.0D + 16.0D * 0.05D) + Math.sqrt(16.0D) * (i * 0.5D);
            assertEquals(expected, curved.evaluate(16.0D), 1e-9D);
        }
        assertEquals(shapesBefore + 1, FormulaEngine.shapeCacheSize());
    }

    @Test
    void partialEvaluationConstantFoldingAndSafeMathWork() {
        OptionalDouble folded = FormulaEngine.tryFoldConstant("base * (1 + bonus)", Map.of("base", 100.0D, "bonus", 0.25D), true);
        assertTrue(folded.isPresent());
        assertEquals(125.0D, folded.getAsDouble(), 1e-9D);

        CompiledFormula baked = FormulaEngine.bindConstants(
                "base * (1 + bonus) + sqrt(level) * scale",
                Map.of("base", 100.0D, "bonus", 0.5D, "scale", 2.0D),
                true,
                "level"
        );
        assertEquals(List.of("level"), baked.referencedVariables());
        assertEquals(158.0D, baked.evaluate(16.0D), 1e-9D);
        assertEquals(150.0D, baked.evaluate(-9.0D), 1e-9D);

        // Safe math protects against div-by-zero, mod-by-zero, negative sqrt, and x^-1
        CompiledFormula safeDiv = FormulaEngine.compileSafe("a / b + a % b + sqrt(c) + b ^ -1", "a", "b", "c");
        assertEquals(0.0D, safeDiv.evaluate(10.0D, 0.0D, -4.0D), 1e-9D);
        assertEquals(5.0D + 0.0D + 2.0D + 0.5D, safeDiv.evaluate(10.0D, 2.0D, 4.0D), 1e-9D);

        // All extended functions & integer power unrolling
        assertEquals(1.0D, FormulaEngine.evaluate("tan(pi / 4)"), 1e-9D);
        assertEquals(Math.PI / 2.0D, FormulaEngine.evaluate("asin(1)"), 1e-9D);
        assertEquals(0.0D, FormulaEngine.evaluate("acos(1)"), 1e-9D);
        assertEquals(Math.PI / 4.0D, FormulaEngine.evaluate("atan(1)"), 1e-9D);
        assertEquals(3.0D, FormulaEngine.evaluate("cbrt(27)"), 1e-9D);
        assertEquals(3.0D, FormulaEngine.evaluate("log2(8)"), 1e-9D);
        assertEquals(2.0D, FormulaEngine.evaluate("log(100)"), 1e-9D);
        assertEquals(3.0D, FormulaEngine.evaluate("log(2, 8)"), 1e-9D);
        assertEquals(-1.0D, FormulaEngine.evaluate("sign(-42)"), 1e-9D);
        assertEquals(1.0D, FormulaEngine.evaluate("signum(9)"), 1e-9D);
        assertEquals(1.0D, FormulaEngine.evaluate("saturate(2.5)"), 1e-9D);
        assertEquals(1.0D, FormulaEngine.evaluate("step(5, 5)"), 1e-9D);
        assertEquals(0.0D, FormulaEngine.evaluate("step(5, 4.9)"), 1e-9D);
        assertEquals(50.0D, FormulaEngine.evaluate("map(5, 0, 10, 0, 100)"), 1e-9D);
        assertEquals(8192.0D, FormulaEngine.compile("x ^ 13").evaluate(2.0D), 1e-9D);
        assertEquals(0.125D, FormulaEngine.compile("x ^ -3").evaluate(2.0D), 1e-9D);
        assertEquals(4.0D, FormulaEngine.compile("x ^ 0.5").evaluate(16.0D), 1e-9D);
        double r = FormulaEngine.compile("rand(10, 20)").evaluateConstant();
        assertTrue(r >= 10.0D && r < 20.0D);
    }

    @Test
    void shortCircuitShortestPathReorderingAndAtMostOnceLazyReadsWork() {
        // Compile-time dead-branch pruning drops dead variable references completely
        CompiledFormula deadAnd = FormulaEngine.compile("0 && expensive > 5");
        assertTrue(deadAnd.isConstant());
        assertEquals(0.0D, deadAnd.evaluateConstant(), 1e-9D);
        assertTrue(deadAnd.referencedVariables().isEmpty());

        CompiledFormula deadOr = FormulaEngine.compile("1 || expensive > 5");
        assertTrue(deadOr.isConstant());
        assertEquals(1.0D, deadOr.evaluateConstant(), 1e-9D);

        CompiledFormula sameBranch = FormulaEngine.compile("if(flag > 0, x * 2, x + x)");
        assertEquals(List.of("x"), sameBranch.referencedVariables());
        assertEquals(14.0D, sameBranch.evaluate(0.0D, 7.0D), 1e-9D);

        // Cost-based shortest-path reordering moves cheap `flag > 0` ahead of `sin(x) > 0.5`
        CompiledFormula reordered = FormulaEngine.compile("sin(x) > 0.5 && flag > 0", "x", "flag");
        int[] reads = new int[2];
        double[] values = {1.0D, 0.0D};
        double resFalse = reordered.evaluateLazy(idx -> {
            reads[idx]++;
            return values[idx];
        });
        assertEquals(0.0D, resFalse, 1e-9D);
        assertEquals(0, reads[0], "Expensive sin(x) branch should be skipped when cheap flag fails");
        assertEquals(1, reads[1]);

        // At-most-once lazy caching when the same variable appears multiple times
        CompiledFormula repeated = FormulaEngine.compile("x > 0 && x < 10 && x * x < 50", "x");
        int[] xReads = {0};
        assertTrue(repeated.evaluateBoolean(idx -> {
            xReads[0]++;
            return 5.0D;
        }));
        assertEquals(1, xReads[0]);

        // Ternary short-circuit reads ONLY the taken branch
        CompiledFormula ternary = FormulaEngine.compile("cond ? a : b", "cond", "a", "b");
        int[] tReads = new int[3];
        double[] tVals = {1.0D, 11.0D, 99.0D};
        assertEquals(11.0D, ternary.evaluateLazy(idx -> {
            tReads[idx]++;
            return tVals[idx];
        }), 1e-9D);
        assertEquals(1, tReads[0]);
        assertEquals(1, tReads[1]);
        assertEquals(0, tReads[2]);

        // Variable default fallback {x:-5} applies on NaN, and IEEE-754 NaN comparisons stay safe
        CompiledFormula withDefault = FormulaEngine.compile("{x:-5} * 2", "x");
        assertEquals(10.0D, withDefault.evaluate(Double.NaN), 1e-9D);
        assertEquals(6.0D, withDefault.evaluate(3.0D), 1e-9D);
        CompiledFormula nanCmp = FormulaEngine.compile("a < 10", "a");
        assertFalse(nanCmp.evaluateBoolean(Double.NaN));
    }

    @Test
    void boundFormulaUnitParserFastTrigAndYamlCodecWork() {
        assertEquals(10L, UnitParser.parseTicks("500ms", 0L, false));
        assertEquals(80L, UnitParser.parseTicks("4s", 0L, false));
        assertEquals(2_400L, UnitParser.parseTicks("2m", 0L, false));
        assertEquals(500L, UnitParser.parseMillis("10t", 0L));
        assertEquals(604_800_000L, UnitParser.parseMillis("1week", 0L));
        assertEquals(1_296_000_000L, UnitParser.parseDuration("2w1d").toMillis());
        assertEquals(12_096_000D, UnitParser.toTicksDouble(1, "w"));
        assertEquals("0.15 + rand(6, 9) + pet_speed", UnitParser.normalizeFormula("15% + 6~9 + pet-speed", false));

        BoundFormula<double[]> affine = BoundFormula.bind(
                "base * 2 + level * 5", 0.0D, false, Map.of("base", 10.0D),
                (name, c) -> arr -> arr[0]
        );
        BoundFormula.Bound1<?> bound1 = assertInstanceOf(BoundFormula.Bound1.class, affine);
        assertEquals(CompiledFormula.Tier.AFFINE, bound1.formula().tier());
        assertEquals(70.0D, affine.eval(new double[]{10.0D}), 1e-9D);
        assertEquals(50.0D, affine.clamped(0.0D, 50.0D).eval(new double[]{10.0D}), 1e-9D);

        int[] lazyReads = new int[2];
        BoundFormula<double[]> branched = BoundFormula.bind(
                "flag > 0 ? fast : slow", 0.0D, false, Map.of(),
                (name, c) -> switch (name) {
                    case "flag" -> arr -> arr[0];
                    case "fast" -> arr -> {
                        lazyReads[0]++;
                        return arr[1];
                    };
                    default -> arr -> {
                        lazyReads[1]++;
                        return arr[2];
                    };
                }
        );
        assertInstanceOf(BoundFormula.LazyN.class, branched);
        assertEquals(42.0D, branched.eval(new double[]{1.0D, 42.0D, 99.0D}), 1e-9D);
        assertEquals(1, lazyReads[0]);
        assertEquals(0, lazyReads[1]);

        BoundFormula<double[]> durTicks = BoundFormula.bindDurationTicks(
                "2s + level * 10t", 20L, Map.of(), Map.of(), null, null, (n, c) -> arr -> arr[0]
        );
        assertEquals(70L, durTicks.evalTicks(new double[]{3.0D}, 1L));
        assertEquals(java.time.Duration.ofMinutes(1).plusSeconds(30), UnitParser.parseDuration("1m30s"));

        for (int deg = 0; deg <= 360; deg += 15) {
            double rad = Math.toRadians(deg);
            assertEquals(Math.sin(rad), FastTrig.sin(rad), 0.002D);
            assertEquals(Math.cos(rad), FastTrig.cos(rad), 0.002D);
        }

        ConfigDiagnostics diag = new ConfigDiagnostics();
        CompiledFormula yamlFormula = FormulaEngine.safeCodec(List.of("level"))
                .decode(YamlLoader.parseString("cost: \"100 * (1 + level * 0.1)\"").asNode().entries().get("cost"), diag);
        assertFalse(diag.hasErrors(), diag::formatReport);
        assertNotNull(yamlFormula);
        assertEquals(150.0D, yamlFormula.evaluate(5.0D), 1e-9D);
    }

    @Test
    void fastTrigFunctionsFoldAtCompileTimeAndCompileToBytecode() {
        CompiledFormula foldedSin = FormulaEngine.compile("fsin(tau / 4)");
        assertEquals(CompiledFormula.Tier.CONSTANT, foldedSin.tier());
        assertEquals(FastTrig.sin(Math.PI * 0.5D), foldedSin.evaluateConstant(), 1e-12D);

        CompiledFormula foldedCos = FormulaEngine.compile("fcos(0)");
        assertEquals(CompiledFormula.Tier.CONSTANT, foldedCos.tier());
        assertEquals(FastTrig.cos(0.0D), foldedCos.evaluateConstant(), 1e-12D);

        CompiledFormula orbit = FormulaEngine.compileSafe("fcos(p * tau + t) * r", "t", "p", "r");
        assertEquals(CompiledFormula.Tier.COMPILED, orbit.tier());
        for (int i = 0; i < 8; i++) {
            double t = i * 0.35D;
            double p = i / 8.0D;
            double r = 1.5D + i * 0.2D;
            assertEquals(FastTrig.cos(p * Math.PI * 2.0D + t) * r, orbit.evaluate(t, p, r), 1e-12D);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void formulaUnitAndBoundBoundariesFailFastAndProtectInputs() {
        assertThrows(NullPointerException.class, () -> FormulaEngine.compile((String) null));
        assertThrows(NullPointerException.class, () -> FormulaEngine.compile("x + 1", (List<String>) null));
        assertThrows(NullPointerException.class, () -> FormulaEngine.compile("x + 1", (String[]) null));
        assertThrows(NullPointerException.class, () -> FormulaEngine.bindConstants("x", null, true));

        CompiledFormula compiled = FormulaEngine.compile("a + b + c + d", "a", "b", "c", "d");
        assertThrows(UnsupportedOperationException.class, () -> compiled.variableNames().add("e"));
        assertThrows(UnsupportedOperationException.class, () -> compiled.referencedVariables().add("e"));

        BoundFormula.DoubleInput<double[]> in0 = arr -> arr[0];
        BoundFormula.DoubleInput<double[]> in1 = arr -> arr[1];
        BoundFormula.DoubleInput<double[]> in2 = arr -> arr[2];
        BoundFormula.DoubleInput<double[]> in3 = arr -> arr[3];
        BoundFormula.DoubleInput<double[]>[] inputs = (BoundFormula.DoubleInput<double[]>[]) new BoundFormula.DoubleInput<?>[]{
                in0, in1, in2, in3
        };
        BoundFormula<double[]> boundN = BoundFormula.of(compiled, inputs);
        inputs[0] = arr -> 999.0D;
        assertEquals(10.0D, boundN.eval(new double[]{1.0D, 2.0D, 3.0D, 4.0D}), 1e-9D);

        assertEquals(40L, UnitParser.parseTicks("  2s  ", 0L, false));
        assertEquals(500L, UnitParser.parseMillis("  10t  ", 0L));
        assertEquals(-1L, UnitParser.tryParseTicks("   ", false));
        assertEquals(-1L, UnitParser.tryParseMillis("   "));
        assertThrows(IllegalArgumentException.class, () -> UnitParser.parseDuration("   "));
        assertThrows(IllegalArgumentException.class, () -> UnitParser.normalizeFormula("   ", false));

        BoundFormula<double[]> durMs = BoundFormula.bindDurationMillis(
                "2s + level * 10t", 100L, Map.of(), Map.of(), null, null, (n, c) -> arr -> arr[0]
        );
        assertEquals(3_500L, durMs.evalMillis(new double[]{3.0D}, 0L));
        assertThrows(NullPointerException.class, () ->
                BoundFormula.bindObject(null, 1.0D, false, null, Map.of(), null, null, (n, c) -> s -> 0.0D));
        assertThrows(NullPointerException.class, () ->
                BoundFormula.bindDurationTicks(10, 1L, Map.of(), null, null, null, (n, c) -> s -> 0.0D));
        assertThrows(NullPointerException.class, () ->
                BoundFormula.bindDurationMillis(10, 1L, Map.of(), Map.of(), null, null, null));
    }
}
