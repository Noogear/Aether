package com.aether.benchmarks;

import com.aether.core.math.CompiledFormula;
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

import java.util.concurrent.TimeUnit;

/**
 * Verifies strict 0 B/op execution ({@code BENCH-01}) on register-backed {@link CompiledFormula}
 * evaluation and 128-bit fixed-point {@link MoneyMath128} economy scaling.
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
    private double level = 42.0D;
    private double base = 1_250.0D;
    private double bonus = 0.35D;
    private double tax = 15.5D;
    private long amountMinor = 98_765_432_100L;
    private long taxPpm = 25_000L;

    @Setup(Level.Trial)
    public void setUp() {
        singleVarFormula = FormulaEngine.compile("100 * (1 + level * 0.05) + sqrt(level) * 2.5");
        threeVarFormula = FormulaEngine.compile("clamp(base * (1 + bonus) - tax, 0, 1000000)");
    }

    @Benchmark
    public double formulaEvaluateSingle() {
        return singleVarFormula.evaluateSingle(level);
    }

    @Benchmark
    public double formulaEvaluateThreeVars() {
        return threeVarFormula.evaluate(base, bonus, tax);
    }

    @Benchmark
    public long moneyMathMultiplyPpm() {
        return MoneyMath128.multiplyPpm(amountMinor, taxPpm, MoneyMath128.Rounding.HALF_UP);
    }
}
