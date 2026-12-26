package com.aether.benchmarks;

import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.engine.protocol.ProtocolPipeline;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import org.jspecify.annotations.Nullable;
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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Measures slot read latency on {@link AetherSession} and protocol tag lookup latency
 * on {@link ProtocolPipeline}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class SessionAndDispatchBenchmark {

    private static final UUID PLAYER_ID = new UUID(0xA37E_2000L, 1L);
    private static final UUID WORLD_ID = new UUID(0xA37E_2000L, 2L);

    private @Nullable ShardedEventLoopGroup loops;
    private @Nullable SessionRegistry sessions;
    private @Nullable ProtocolPipeline pipeline;
    private @Nullable AetherSession session;
    private @Nullable SessionKey<String> key;

    @Setup(Level.Trial)
    public void setUp() {
        ShardedEventLoopGroup group = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> {
            throw new AssertionError(ex);
        });
        SessionRegistry registry = SessionRegistry.forStandalone();
        ProtocolPipeline pipe = new ProtocolPipeline(group, registry);
        SessionKey<String> slotKey = registry.keys().register("bench:state", null, null, false);
        AetherSession active = registry.attachSynthetic(PLAYER_ID, WORLD_ID);
        active.set(slotKey, "value");
        this.loops = group;
        this.sessions = registry;
        this.pipeline = pipe;
        this.session = active;
        this.key = slotKey;
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (pipeline != null) {
            pipeline.close();
        }
        if (sessions != null) {
            sessions.close();
        }
        if (loops != null) {
            loops.close();
        }
    }

    @Benchmark
    public @Nullable String sessionGetSlot() {
        return session.get(key);
    }

    @Benchmark
    public @Nullable String sessionFindAndGet() {
        AetherSession active = sessions.find(PLAYER_ID);
        return active != null ? active.get(key) : null;
    }

    @Benchmark
    public boolean hasInboundHooks() {
        return pipeline.hasInboundHooksFor(String.class);
    }

    @Benchmark
    public boolean hasOutboundHooks() {
        return pipeline.hasOutboundHooksFor(Object.class);
    }
}
