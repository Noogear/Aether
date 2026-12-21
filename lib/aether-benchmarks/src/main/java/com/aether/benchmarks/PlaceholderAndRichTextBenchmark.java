package com.aether.benchmarks;

import com.aether.engine.text.CompiledNamespace;
import com.aether.engine.text.CompiledPlaceholderTemplate;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderBackend;
import com.aether.engine.text.PlaceholderEvalScope;
import com.aether.engine.text.PlaceholderService;
import net.kyori.adventure.text.Component;
import org.bukkit.OfflinePlayer;
import org.jspecify.annotations.Nullable;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

import java.util.concurrent.TimeUnit;

/**
 * Verifies {@code BENCH-01} allocation budgets on:
 * <ul>
 *   <li>Generation-stamped Handle Pinning direct O(1) route invocation (zero cache layer)</li>
 *   <li>{@link PlaceholderEvalScope} per-frame deduplication (16 repeated external reads amortized)</li>
 *   <li>{@link CompiledRichText} static Adventure {@link Component} zero-allocation fast path</li>
 * </ul>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class PlaceholderAndRichTextBenchmark {

    private PlaceholderService service = new PlaceholderService();
    private CompiledPlaceholderTemplate pinnedTemplate = CompiledPlaceholderTemplate.compile("%bench_bal%");
    private CompiledPlaceholderTemplate externalTemplate = CompiledPlaceholderTemplate.compile("%ext_rank%");
    private CompiledRichText staticRichText = CompiledRichText.compile("<gold><bold>Aether Hub</bold></gold>");

    @Setup(Level.Trial)
    public void setUp() {
        service = new PlaceholderService();
        CompiledNamespace ns = CompiledNamespace.builder("bench")
                .exact("bal", p -> "12500")
                .build();
        service.registerNamespace(ns);
        service.setBackend(new PlaceholderBackend() {
            @Override public long generation() { return 1L; }
            @Override public @Nullable Object lookupHandle(String namespace, boolean relational) {
                return "ext".equals(namespace) ? "EXT_HANDLE" : null;
            }
            @Override public @Nullable String resolveWithHandle(Object handle, @Nullable OfflinePlayer p, String params) {
                return "VIP";
            }
            @Override public @Nullable String resolve(@Nullable OfflinePlayer p, String namespace, String params) {
                return null;
            }
        });
        pinnedTemplate = service.compile("%bench_bal%");
        externalTemplate = service.compile("%ext_rank%");
        staticRichText = service.compileRichText("<gold><bold>Aether Hub</bold></gold>");
        pinnedTemplate.token(0).evaluate(service, null, null);
        externalTemplate.token(0).evaluate(service, null, null);
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        service.close();
    }

    @Benchmark
    public @Nullable String placeholderPinnedRouteDirect() {
        return pinnedTemplate.token(0).evaluate(service, null, null);
    }

    @Benchmark
    @OperationsPerInvocation(16)
    public void placeholderEvalScopeFrameDedup(Blackhole bh) {
        PlaceholderEvalScope.run(() -> {
            CompiledPlaceholderTemplate.CompiledToken token = externalTemplate.token(0);
            for (int i = 0; i < 16; i++) {
                bh.consume(token.evaluate(service, null, null));
            }
        });
    }

    @Benchmark
    public Component placeholderRichTextStaticFastPath() {
        return staticRichText.render(service, null, null);
    }
}
