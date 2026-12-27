package com.aether.benchmarks;

import com.aether.core.config.ConfigInterpolator;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.ui.hud.HudArbitrator;
import com.aether.engine.ui.hud.HudFixture;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Verifies {@code BENCH-01} allocation budgets on cached translatable {@link MessageBundle} hits,
 * {@link ConfigInterpolator} no-placeholder fast paths, and one steady-state HUD heartbeat callback.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class TextConfigAndHudBenchmark {

    private Path tempDir = Path.of(".");
    private final ResourceScope scope = new ResourceScope(error -> { throw new IllegalStateException(error); });
    private @Nullable MessageBundle catalog;
    private final HudFixture fixture = new HudFixture();
    private Runnable heartbeat;

    @Setup(Level.Trial)
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("aether-jmh-text-");
        byte[] yaml = "prefix: '<gold>[Aether]</gold> '\nshop:\n  purchased: '<prefix><green>Purchase complete!'\n".getBytes(StandardCharsets.UTF_8);
        catalog = new MessageBundle("bench", tempDir, ignored -> new ByteArrayInputStream(yaml), scope);
        catalog.render("shop.purchased");

        var hud = fixture.hud;
        UUID playerId = new UUID(0x1234L, 0x5678L);
        var session = fixture.attach(playerId);
        hud.setActionBar(session, Key.key("aether", "mana"), 10, Component.text("Mana 100/100"), 0L);
        hud.setBossBar(session, Key.key("aether", "quest"),
                new HudArbitrator.BossBarSpec(10, Component.text("Quest"), 0.5F, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS, 0L));
        heartbeat = fixture.heartbeat(playerId);
        heartbeat.run();
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        fixture.close();
        scope.close();
        for (var locale : MessageBundle.locales(tempDir)) {
            Path dir = tempDir.resolve("lang").resolve(locale);
            Files.deleteIfExists(dir.resolve("messages.yml"));
            Files.deleteIfExists(dir);
        }
        Files.deleteIfExists(tempDir.resolve("lang"));
        Files.deleteIfExists(tempDir);
    }

    @Benchmark
    public Component miniMessageCacheStaticHit() {
        return Objects.requireNonNull(catalog).render("shop.purchased");
    }

    @Benchmark
    public String configInterpolatorLiteralFastPath() {
        return ConfigInterpolator.ENV.interpolateString("Price is $100 gold", null, "shop.price", null);
    }

    @Benchmark
    public void hudArbitratorSteadyTick() {
        heartbeat.run();
    }
}
