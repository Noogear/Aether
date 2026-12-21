package com.aether.benchmarks;

import com.aether.core.config.ConfigInterpolator;
import com.aether.engine.text.MessageCatalog;
import com.aether.engine.ui.hud.HudArbitrator;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Verifies {@code BENCH-01} allocation budgets on pre-rendered {@link MessageCatalog} hits,
 * {@link ConfigInterpolator} no-placeholder fast paths, and steady-state {@link HudArbitrator#tick()}.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class TextConfigAndHudBenchmark {

    private Path tempDir = Path.of(".");
    private MessageCatalog catalog = createDummyCatalog();
    private HudArbitrator hud = new HudArbitrator(3);

    private static MessageCatalog createDummyCatalog() {
        return MessageCatalog.builder("bench-init", Path.of("build/tmp/bench-init.yml")).build();
    }

    @Setup(Level.Trial)
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("aether-jmh-text-");
        Path file = tempDir.resolve("messages.yml");
        Files.writeString(file, "prefix: '<gold>[Aether]</gold> '\nshop:\n  purchased: '<prefix><green>Purchase complete!'\n", StandardCharsets.UTF_8);
        catalog = MessageCatalog.builder("bench", file).build();
        catalog.render("shop.purchased");

        hud = new HudArbitrator(3);
        UUID playerId = new UUID(0x1234L, 0x5678L);
        hud.setActionBar(playerId, Key.key("aether", "mana"), 10, Component.text("Mana 100/100"), 0L);
        hud.setBossBar(playerId, Key.key("aether", "quest"),
                new HudArbitrator.BossBarSpec(10, Component.text("Quest"), 0.5F, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS, 0L));
        hud.tick();
    }

    @TearDown(Level.Trial)
    public void tearDown() throws IOException {
        hud.close();
        if (Files.exists(tempDir)) {
            Files.deleteIfExists(tempDir.resolve("messages.yml"));
            Files.deleteIfExists(tempDir);
        }
    }

    @Benchmark
    public Component miniMessageCacheStaticHit() {
        return catalog.render("shop.purchased");
    }

    @Benchmark
    public String configInterpolatorLiteralFastPath() {
        return ConfigInterpolator.ENV.interpolateString("Price is $100 gold", null, "shop.price", null);
    }

    @Benchmark
    public void hudArbitratorSteadyTick() {
        hud.tick();
    }
}
