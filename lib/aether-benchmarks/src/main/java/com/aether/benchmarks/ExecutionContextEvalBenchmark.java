package com.aether.benchmarks;

import com.aether.core.execution.ActionNode;
import com.aether.core.execution.ActionProgram;
import com.aether.core.execution.ActionRuntime;
import com.aether.core.execution.CompiledText;
import com.aether.core.execution.ConditionExpr;
import com.aether.core.execution.ContextKey;
import com.aether.core.execution.ContextSchema;
import com.aether.core.execution.ExecutionContext;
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

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Measures slot read latency, condition evaluation latency, and {@code when}/{@code switch}
 * dispatch latency on {@link ExecutionContext} and {@link ActionProgram}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class ExecutionContextEvalBenchmark {

    private static final ActionRuntime NOOP_RUNTIME = new ActionRuntime() {
        @Override public void runPlayerCommand(ExecutionContext ctx, CompiledText cmd) {}
        @Override public void runConsoleCommand(ExecutionContext ctx, CompiledText cmd) {}
        @Override public void sendMessage(ExecutionContext ctx, CompiledText text) {}
        @Override public void sendActionBar(ExecutionContext ctx, CompiledText text) {}
        @Override public void showTitle(ExecutionContext ctx, ActionNode.Title title) {}
        @Override public void playSound(ExecutionContext ctx, ActionNode.Sound sound) {}
        @Override public void scheduleDelay(ExecutionContext ctx, long ticks, Runnable cont) {}
    };

    private ContextKey<String> actionKey = ContextSchema.builder().register("bench:action");
    private ExecutionContext ctx = ExecutionContext.create();
    private ConditionExpr condition = ConditionExpr.ALWAYS_TRUE;
    private ActionProgram switchProgram = ActionProgram.EMPTY;

    @Setup(Level.Trial)
    public void setUp() {
        ContextSchema.Builder builder = ContextSchema.builder();
        ContextKey<String> key = builder.register("click", "bench:click", (v, f, q) -> "type".equals(f) ? v : null);
        ContextSchema schema = builder.build();
        this.actionKey = key;
        this.ctx = ExecutionContext.create(schema);
        this.ctx.set(key, "LEFT");
        this.condition = ConditionExpr.parse("{click.type} == LEFT");
        this.switchProgram = ActionProgram.of(List.of(new ActionNode.Switch(
                CompiledText.compile("{click.type}"),
                Map.of(
                        "LEFT", ActionProgram.of(List.of(ActionNode.Return.INSTANCE)),
                        "RIGHT", ActionProgram.of(List.of(ActionNode.Return.INSTANCE))
                ),
                ActionProgram.EMPTY
        )));
    }

    @Benchmark
    public String contextGetSlot() {
        return ctx.require(actionKey);
    }

    @Benchmark
    public boolean evalCondition() {
        return condition.test(ctx);
    }

    @Benchmark
    public int execSwitchDispatch() {
        return switchProgram.execute(ctx, NOOP_RUNTIME).ordinal();
    }
}
