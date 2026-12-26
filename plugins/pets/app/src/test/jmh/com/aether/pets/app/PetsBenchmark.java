package com.aether.pets.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.WeightedPool;
import com.aether.core.config.YamlLoader;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.engine.item.ItemMatcher;
import com.aether.engine.spatial.BoundedAStar3D;
import com.aether.engine.spatial.FlightSpace;
import com.aether.engine.text.CompiledRichText;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.PlaceholderService;
import com.aether.pets.api.PetMode;
import com.aether.pets.api.PetUserData;
import com.aether.pets.app.action.ActionDslCompiler;
import com.aether.pets.app.action.ActionMotion;
import com.aether.pets.app.action.ActionStateMachine;
import com.aether.pets.app.action.ActionTriggers.ImpulseRule;
import com.aether.pets.app.config.PetsRuntimeConfig;
import com.aether.pets.app.headless.PetPlaceholders;
import com.aether.pets.app.navigation.PetNavigator;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.EntityType;
import org.bukkit.inventory.ItemStack;
import org.joml.Vector3f;
import org.openjdk.jmh.annotations.*;

import java.nio.file.Files;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Pets computation kernels using precompiled action, scene and text inputs. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 3, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
@State(Scope.Thread)
public class PetsBenchmark {
    private final PetNavigator.NavStepResult out = new PetNavigator.NavStepResult();
    private final ActionStateMachine.FrameOutput frame = new ActionStateMachine.FrameOutput();
    private final ActionMotion.MotionOutput motion = new ActionMotion.MotionOutput();
    private final org.joml.Vector3f scratch = new org.joml.Vector3f();
    private final ResourceScope scope = new ResourceScope(ex -> { throw new AssertionError(ex); });
    private final PlaceholderService service = new PlaceholderService();
    private final CompiledRichText label = CompiledRichText.compile("%aetherpets_pet_id%");
    private final String[] values = new String[label.placeholderCount()];
    private final ItemMatcher matcher = ItemMatcher.material(Material.DIAMOND_HELMET);
    private final ItemStack helmet = new ItemStack() {
        @Override public boolean isEmpty() { return false; }
        @Override public Material getType() { return Material.DIAMOND_HELMET; }
    };
    private PetNavigator navigator;
    private FlightSpace space;
    private ActionStateMachine machine;
    private ActionMotion gyro;
    private OfflinePlayer owner;
    private int ticks;

    @Setup
    public void prepare() throws Exception {
        var host = new AetherPetsPhase3Test.StubActionHost(EntityType.ALLAY);
        UUID id = UUID.randomUUID();
        owner = AetherPetsPhase4Test.fakeOfflinePlayer(id);
        var def = host.template().definition();
        var data = new PetUserData(id, "Test", def.id(),
                new PetUserData.Preferences(true, null, true, false, PetMode.COMFORT_HOVER, false),
                Map.of(new PetUserData.Slot(def.id(), "helmet"),
                        new PetUserData.Equipment("test", false, "diamond_helmet")));
        var src = new AetherPetsPhase4Test.StubPlaceholderSource(id, data, Map.of(def.id(), def),
                AetherPetsPhase4Test.fakeActivePet(id, def, "idle"));
        var lang = new MessageBundle("pets", Files.createTempDirectory("pets-bench"),
                path -> AetherPetsPlugin.class.getResourceAsStream("/" + path), scope);
        service.registerNamespace(new PetPlaceholders(src, service, lang).buildNamespace());
        labelSample();
        if (!def.id().equals(values[0]) || labelSample()) throw new IllegalStateException("Unexpected label " + values[0]);
        space = FlightSpace.empty(new FlightSpace.Request(id, 0, 64, 0, 3, 0.5, 0.9, 1));
        navigator = new PetNavigator(1, 65, 0, PetsRuntimeConfig.MovementConfig.DEFAULT,
                false, new BoundedAStar3D());
        navigator.snapTo(1, 65, 0, 0, 0);
        navigator.publish(space, 2);
        var catalog = ActionDslCompiler.compilePack(Map.of("bench.yml", YamlLoader.parseString("""
                actions:
                  steady:
                    duration: 0
                    motion:
                      - { type: sway, right: 0.2, freq: 0.4 }
                  spin:
                    duration: 40
                    motion:
                      - { type: display_gyro, pulse-amp: 0.2, turns: 1 }
                """)), 1L, new ConfigDiagnostics());
        machine = new ActionStateMachine(host);
        machine.startCompiled(catalog.find("steady"));
        gyro = catalog.find("spin").timeline().motions()[0];
    }

    @TearDown
    public void close() {
        service.close();
        scope.close();
    }

    @Benchmark public double hover() { return step(0); }
    @Benchmark public double moving() { return step((ticks & 128) == 0 ? 1.8 : -1.8); }
    @Benchmark public boolean collision() { return space.clear(0, 64, 0, 1, 65, 1); }
    @Benchmark public boolean equipment() { return matcher.matches(helmet); }
    @Benchmark public String placeholder() { return service.resolve(owner, "aetherpets", "pet_id"); }
    @Benchmark public String petName() { return service.resolve(owner, "aetherpets", "pet_name"); }
    @Benchmark public String equipmentCount() { return service.resolve(owner, "aetherpets", "equipped_count"); }
    @Benchmark public String equipmentSlot() { return service.resolve(owner, "aetherpets", "equipped_helmet"); }
    @Benchmark public boolean labelSample() { return label.sampleInto(service, owner, null, values); }

    @Benchmark
    public double sustained() {
        machine.tick(frame);
        return frame.right;
    }

    @Benchmark
    public float rotation() {
        motion.reset();
        gyro.evaluate(ticks++ % 40, 1, true, scratch, motion);
        return motion.dispRotY;
    }

    private double step(double x) {
        navigator.step(++ticks, 1, 2, x, 65.6, 0, 0, false, 0, 0, 0, out);
        return out.renderX + out.renderY + out.renderZ;
    }

    /** One flight computation per operation over two sizes of working set. */
    @State(Scope.Thread)
    public static class Population {
        @Param({"100", "10000"}) public int count;
        private PetNavigator[] active;
        private int index;
        private long frame;

        @Setup public void prepare() {
            var search = new BoundedAStar3D();
            var space = FlightSpace.empty(new FlightSpace.Request(UUID.randomUUID(), 0, 64, 0, 3, 0.5, 0.9, 1));
            active = new PetNavigator[count];
            for (int i = 0; i < count; i++) {
                var nav = new PetNavigator(1, 65, 0, PetsRuntimeConfig.MovementConfig.DEFAULT,
                        false, search);
                nav.snapTo(1, 65, 0, 0, 0);
                nav.publish(space, 2);
                active[i] = nav;
            }
        }
    }

    @Benchmark public double populationStep(Population p) {
        if (p.index == p.count) {
            p.index = 0;
            p.frame++;
        }
        var nav = p.active[p.index++];
        return nav.step(p.frame, p.index, 2, 0, 65.6, 0, 0, false, 0, 0, 0, out)
                ? out.renderY : nav.physicsY();
    }

    /** Replay a fixed input burst with filtering before or after shard admission. */
    @State(Scope.Thread)
    public static class SwingReplay {
        @Param({"before", "after"}) public String policy;
        private final ImpulseRule[] rules = new ImpulseRule[256];
        private final UUID owner = UUID.randomUUID();
        private final ShardedEventLoopGroup loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> {
            throw new AssertionError(ex);
        });
        private int accepted;
        private boolean early;

        @Setup public void start() {
            early = "after".equals(policy);
            for (int i = 0; i < rules.length; ++i) {
                rules[i] = new ImpulseRule(true, 0, 18, 30, false, -1, WeightedPool.EMPTY);
            }
        }

        @TearDown public void stop() { loops.close(); }
    }

    @Benchmark
    @OperationsPerInvocation(256)
    public int swingIngress(SwingReplay replay) throws Exception {
        int queued = 0;
        for (var rule : replay.rules) {
            if (replay.early && !rule.acceptsAttack(true)) continue;
            replay.loops.executeFor(replay.owner, () -> {
                if (rule.acceptsAttack(true)) replay.accepted++;
            });
            queued++;
        }
        if (queued > 0) {
            int count = replay.loops.shardFor(replay.owner).submit(() -> replay.accepted, 5, TimeUnit.SECONDS).get();
            if (count != 0) throw new AssertionError("Unexpected reaction");
        }
        return queued;
    }
}
