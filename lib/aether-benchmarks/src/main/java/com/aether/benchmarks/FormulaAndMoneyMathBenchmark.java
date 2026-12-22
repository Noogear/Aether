package com.aether.benchmarks;

import com.aether.core.math.BoundFormula;
import com.aether.core.math.CompiledFormula;
import com.aether.core.math.FastTrig;
import com.aether.core.math.FormulaEngine;
import com.aether.gameplay.economy.MoneyMath128;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.IntToDoubleFunction;

/**
 * Verifies 0 B/op execution ({@code BENCH-01}) across bytecode-compiled {@link CompiledFormula},
 * affine {@link BoundFormula} pre-baking, lazy short-circuit evaluation, {@link FastTrig},
 * and 128-bit fixed-point {@link MoneyMath128} economy scaling.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class FormulaAndMoneyMathBenchmark {

    private CompiledFormula singleVarFormula = FormulaEngine.compile("1");
    private CompiledFormula threeVarFormula = FormulaEngine.compile("1");
    private CompiledFormula affinePrebakedFormula = FormulaEngine.compile("1");
    private CompiledFormula shortCircuitFormula = FormulaEngine.compile("1");
    private BoundFormula<FormulaAndMoneyMathBenchmark> boundAffine = BoundFormula.zero();
    private IntToDoubleFunction shortCircuitReader = idx -> 0.0D;
    private double level = 42.0D;
    private double base = 1_250.0D;
    private double bonus = 0.35D;
    private double tax = 15.5D;
    private double angle = 1.2345D;
    private long amountMinor = 98_765_432_100L;
    private long taxPpm = 25_000L;

    @Setup(Level.Trial)
    public void setUp() {
        singleVarFormula = FormulaEngine.compile("100 * (1 + level * 0.05) + sqrt(level) * 2.5");
        threeVarFormula = FormulaEngine.compile("clamp(base * (1 + bonus) - tax, 0, 1000000)");
        affinePrebakedFormula = FormulaEngine.compile("100 * (1 + level * 0.05) + level * 2 - 20");
        shortCircuitFormula = FormulaEngine.compile("sin(x) > 0.5 && flag > 0", "x", "flag");
        shortCircuitReader = idx -> idx == 0 ? angle : 0.0D;
        boundAffine = BoundFormula.bind(
                "clamp(base * (1 + level * 0.05), 0, 100000)",
                0.0D,
                false,
                Map.of("base", 100.0D),
                (name, c) -> state -> state.level
        );
    }

    @Benchmark
    public double formulaEvaluateSingle() {
        return singleVarFormula.evaluate(level);
    }

    @Benchmark
    public double formulaEvaluateThreeVars() {
        return threeVarFormula.evaluate(base, bonus, tax);
    }

    @Benchmark
    public double formulaEvaluateAffinePrebaked() {
        return affinePrebakedFormula.evaluate(level);
    }

    @Benchmark
    public double formulaEvaluateBoundAffine() {
        return boundAffine.eval(this);
    }

    @Benchmark
    public double formulaEvaluateShortCircuitLazy() {
        return shortCircuitFormula.evaluateLazy(shortCircuitReader);
    }

    @Benchmark
    public double fastTrigSinCos() {
        return FastTrig.sin(angle) + FastTrig.cos(angle);
    }

    @Benchmark
    public long moneyMathMultiplyPpm() {
        return MoneyMath128.multiplyPpm(amountMinor, taxPpm, MoneyMath128.Rounding.HALF_UP);
    }
}
