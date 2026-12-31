package com.aether.pets.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.SourceSpan;
import com.aether.core.config.WeightedPool;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.engine.scene.SceneHandle;
import com.aether.engine.spatial.BoundedAStar3D;
import com.aether.engine.spatial.FlightSpace;
import com.aether.engine.spatial.PlayerSpatialService;
import com.aether.engine.spatial.SpringMover;
import com.aether.pets.api.ActivePet;
import com.aether.pets.api.PetAction;
import com.aether.pets.api.PetDefinition;
import com.aether.pets.app.action.ActionCoordinator;
import com.aether.pets.app.action.ActionDslCompiler;
import com.aether.pets.app.action.ActionHost;
import com.aether.pets.app.action.ActionMotion;
import com.aether.pets.app.action.ActionOp;
import com.aether.pets.app.action.ActionStateMachine;
import com.aether.pets.app.action.ActionTriggers;
import com.aether.pets.app.action.OwnerGestureDetector;
import com.aether.pets.app.appearance.PetAppearanceCompiler;
import com.aether.pets.app.appearance.PetTemplateLoader.AppearanceKind;
import com.aether.pets.app.appearance.PetTemplateLoader.CompiledPetTemplate;
import com.aether.pets.app.appearance.PetTemplateLoader;
import com.aether.pets.app.config.PetsRuntimeConfig;
import com.aether.pets.app.config.PetsVisualConfig;
import com.aether.pets.app.navigation.PetNavigator;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;
import org.bukkit.entity.Display;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ItemDisplay;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherPetsPhase3Test {
    @Test
    void emptyFoodListUsesBundledFoodAndStatusEventsRetainSpeciesLimits() {
        var fromJar = ActionTriggers.CODEC.decodeOrThrow(YamlLoader.loadResource(getClass(), "/actions/triggers.yml"));
        var empty = ActionTriggers.CODEC.decodeOrThrow(YamlLoader.parseString("interaction: {feed: {items: []}}"));
        assertNotNull(fromJar.interaction().feed().matcher());
        assertEquals(fromJar.interaction().feed().matcher(), empty.interaction().feed().matcher());
        var diag = new ConfigDiagnostics();
        var op = assertInstanceOf(ActionOp.StatusOp.class, ActionOp.compileLine("ink", "status SQUID_INK", "test",
                SourceSpan.UNKNOWN, ActionTriggers.GlobalSettings.DEFAULT, diag));
        assertFalse(diag.hasErrors());
        assertTrue(op.supports(EntityType.GLOW_SQUID));
        assertTrue(op.supports(EntityType.SQUID));
        assertFalse(op.supports(EntityType.WOLF));
        assertEquals(19, op.event().eventId());
    }


    private static ActionDslCompiler.ActionCatalog loadBundledActions() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        Map<String, YamlSection> pack = new LinkedHashMap<>();
        for (String name : List.of("general.yml", "species.yml", "reactions.yml", "custom.yml", "triggers.yml")) {
            pack.put(name, YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/actions/" + name)));
        }
        ActionDslCompiler.ActionCatalog catalog = ActionDslCompiler.compilePack(pack, 1L, diag);
        assertEquals(0, diag.errorCount(), diag::formatReport);
        assertEquals(0, diag.warningCount(), diag::formatReport);
        return catalog;
    }

    @Test
    void all75BundledActionsAndTriggersCompileWithZeroErrorsAndWarnings() {
        ActionDslCompiler.ActionCatalog catalog = loadBundledActions();
        assertEquals(75, catalog.byId().size(), () -> "Loaded actions: " + catalog.byId().keySet());
        for (String lang : List.of("en_us", "zh_cn")) {
            var entries = YamlLoader.loadStream(AetherPetsPlugin.class.getResourceAsStream("/lang/" + lang + "/messages.yml")).flattenStrings();
            catalog.byId().forEach((id, action) -> {
                var name = (TranslatableComponent) action.description();
                assertEquals("aether.pets.descriptions." + id, name.key());
                assertTrue(entries.containsKey("descriptions." + id), id);
            });
        }
        assertNotNull(catalog.find("custom_star_vortex"));
        assertNotNull(catalog.find("special"));
        assertNotNull(catalog.find("glow_squid_ink"));
        assertNotNull(catalog.find("allay_dance"));
        assertNotNull(catalog.find("armadillo_roll"));
        assertNotNull(catalog.find("idle_curious_look"));
        assertNotNull(catalog.find("dash_strike"));

        // Verify FormulaEngine expression motion evaluates finite non-zero coordinates
        var star = catalog.find("custom_star_vortex");
        ActionMotion.MotionOutput out = new ActionMotion.MotionOutput();
        Vector3f scratch = new Vector3f();
        out.reset();
        star.timeline().motions()[0].evaluate(12, 1.0F, false, scratch, out);
        assertTrue(Double.isFinite(out.right) && Double.isFinite(out.up) && Double.isFinite(out.forward));
        assertTrue(Math.abs(out.up) > 0.1D);
        assertTrue(Math.abs(out.yaw) > 10.0F);

        // Verify triggers.yml species routing
        String armadilloSpecial = catalog.triggers().resolveRoute("special", EntityType.ARMADILLO, ThreadLocalRandom.current());
        assertEquals("armadillo_roll", armadilloSpecial);
        String wolfNod = catalog.triggers().resolveRoute("react_shake", EntityType.WOLF, ThreadLocalRandom.current());
        assertEquals("wolf_shake", wolfNod);
        catalog.triggers().validate(id -> catalog.find(id) != null);
        assertEquals(106, catalog.triggers().speciesRoutes().values().stream().mapToInt(Map::size).sum());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> catalog.triggers().validate(id -> false));
        assertTrue(catalog.triggers().idle().enabled());
        var impulses = catalog.triggers().reactions().activeImpulses();
        assertFalse(impulses.attack().acceptsAttack(true));
        assertTrue(impulses.attack().acceptsAttack(false));
        assertFalse(impulses.hurt().acceptsDamage(0.49));
        assertTrue(impulses.hurt().acceptsDamage(0.5));
        assertNotNull(catalog.triggers().interaction().feed().matcher());
    }

    @Test
    void all18MotionKindsEvaluateCleanly() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        String yaml = """
                actions:
                  all_motions:
                    duration: 40
                    motion:
                      - { type: offset, right: 0.2, up: 0.1, forward: 0.3, yaw: 10, pitch: 5 }
                      - { type: hop, height: 0.4, bounces: 2, spin: 90 }
                      - { type: lunge, forward: 0.5, height: 0.2, pitch: -10 }
                      - { type: orbit, radius: 0.5, turns: 1 }
                      - { type: figure_eight, width: 0.5, depth: 0.3 }
                      - { type: spin, turns: 1, lift: 0.1 }
                      - { type: sway, right: 0.2, freq: 0.4 }
                      - { type: shiver, right: 0.05, interval: 2 }
                      - { type: nod, angle: 20, cycles: 2 }
                      - { type: shake, angle: 25, cycles: 2 }
                      - { type: helix_ascent, radius: 0.3, height: 0.5, turns: 1 }
                      - { type: swoop_dive, depth: 0.3, forward: 0.4 }
                      - { type: backflip_arc, height: 0.5, back-kick: 0.1 }
                      - { type: zigzag_dart, right: 0.4, zigs: 2 }
                      - { type: spring_bounce, height: 0.4, bounces: 2, decay: 1.5 }
                      - { type: keyframes, frames: ["0 0 0 0", "20 0.5 0.2 0", "40 0 0 0"] }
                      - { type: limb_keyframes, limb: RIGHT_ARM, frames: ["0 0 0 0", "20 -90 0 0"] }
                      - { type: display_gyro, pulse-amp: 0.2, turns: 1 }
                      - { type: expr, right: "sin(p * TAU) * 0.3", up: "smoothstep(p) * 0.2" }
                """;
        var catalog = ActionDslCompiler.compilePack(Map.of("m.yml", YamlLoader.parseString(yaml)), 1L, diag);
        assertEquals(0, diag.errorCount(), diag::formatReport);
        assertEquals(0, diag.warningCount(), diag::formatReport);
        var act = catalog.find("all_motions");
        assertEquals(19, act.timeline().motions().length);
        ActionMotion.MotionOutput out = new ActionMotion.MotionOutput();
        Vector3f scratch = new Vector3f();
        for (int t = 0; t < 40; t++) {
            out.reset();
            for (ActionMotion m : act.timeline().motions()) {
                m.evaluate(t, 1.0F, true, scratch, out);
            }
            assertTrue(Double.isFinite(out.right) && Double.isFinite(out.up) && Double.isFinite(out.forward));
        }
    }

    @Test
    void actionStateMachineHandlesPreemptionOwnerMovedAndSustainedRollback() {
        StubActionHost host = new StubActionHost(EntityType.ALLAY);
        ActionStateMachine sm = new ActionStateMachine(host);
        ActionStateMachine.FrameOutput frame = new ActionStateMachine.FrameOutput();

        ConfigDiagnostics diag = new ConfigDiagnostics();
        var cat = ActionDslCompiler.compilePack(Map.of("t.yml", YamlLoader.parseString("""
                actions:
                  low_idle:
                    category: IDLE
                    duration: 0
                    stop-when: [OWNER_MOVED]
                    motion:
                      - { type: offset, up: 0.75 }
                    timeline:
                      0: ['pose SITTING']
                  high_emote:
                    category: EMOTE
                    duration: 4
                    motion:
                      - { type: hop, height: 0.5, bounces: 1 }
                """)), 1L, diag);
        var low = cat.find("low_idle");
        var high = cat.find("high_emote");

        // Start low idle sustained action
        assertEquals(PetAction.Result.STARTED, sm.startCompiled(low));
        sm.tick(frame);
        assertTrue(frame.active);
        assertEquals("low_idle", host.lastActionId);
        assertTrue(host.visualUpdates > 0);

        var unsupported = new PetAction() {
            public String id() { return "unavailable"; }
            public Category category() { return Category.EMOTE; }
            public int durationTicks() { return 1; }
            public boolean supports(EntityType type) { return false; }
            public void onTick(Context ctx) { throw new AssertionError("rejected action ran"); }
        };
        long original = sm.sequence();
        for (int tick = 2; tick <= 200; tick++) {
            sm.tick(frame);
            if (tick == 44) assertEquals(PetAction.Result.UNSUPPORTED, sm.startSpi(unsupported));
            assertEquals(tick >= 45, sm.indefiniteFor(45));
            assertTrue(frame.active, "infinite action tick " + tick);
            assertEquals(original, sm.sequence());
            assertEquals(0.75, frame.up, 0.00001, "motion tick " + tick);
        }
        host.ownerX = 5.0D;
        sm.tick(frame);
        assertFalse(sm.isRunning());
        assertNull(host.lastActionId);

        // High priority preempts low priority; low cannot preempt high
        assertEquals(PetAction.Result.STARTED, sm.startCompiled(low));
        assertTrue(sm.sequence() > original);
        assertEquals(PetAction.Result.STARTED, sm.startCompiled(high));
        assertEquals(PetAction.Result.BLOCKED, sm.startCompiled(low));
        for (int i = 0; i < 6; i++) {
            sm.tick(frame);
        }
        assertFalse(sm.isRunning());
    }

    @Test
    void ownerGestureDetectorRecognizesNodShakeJumpSustainedAndIdle() {
        ActionDslCompiler.ActionCatalog catalog = loadBundledActions();
        ActionTriggers triggers = catalog.triggers();
        OwnerGestureDetector detector = new OwnerGestureDetector();
        OwnerGestureDetector.TriggerSignal sig = new OwnerGestureDetector.TriggerSignal();

        // Initialize baseline
        detector.step(triggers, 0, 64, 0, 0.0F, 0.0F, 0L, false, false, false, false, false, false, false, sig);
        // Nod oscillation: 0 -> +15 -> -15 -> +15
        detector.step(triggers, 0, 64, 0, 0.0F, 15.0F, 0L, false, false, false, false, false, false, false, sig);
        detector.step(triggers, 0, 64, 0, 0.0F, -15.0F, 0L, false, false, false, false, false, false, false, sig);
        detector.step(triggers, 0, 64, 0, 0.0F, 15.0F, 0L, false, false, false, false, false, false, false, sig);
        assertEquals("react_nod", sig.startActionId);

        // Jump rising edge triggers jump reaction
        detector.step(triggers, 0, 64, 0, 0.0F, 0.0F, 1L, false, false, false, false, false, false, false, sig);
        assertEquals("react_hop", sig.startActionId);

        // Sustained sleep starts after hold-ticks (4) and stops when waking
        String started = null;
        for (int i = 0; i < 6; i++) {
            detector.step(triggers, 0, 64, 0, 0.0F, 0.0F, 1L, false, false, false, false, true, false, false, sig);
            if (sig.startActionId != null) {
                started = sig.startActionId;
                detector.started(sig, "mapped_sleep", 5, triggers);
            }
        }
        assertEquals("react_sleep", started);
        detector.step(triggers, 0, 64, 0, 0.0F, 0.0F, 1L, false, false, false, false, false, false, false, sig);
        assertEquals("mapped_sleep", sig.stopActionId);
        assertEquals(5, sig.stopInstance);

        // Idle trigger fires after delay + attempt interval while stationary
        boolean idleSeen = false;
        for (int i = 0; i < 260; i++) {
            detector.step(triggers, 0, 64, 0, 0.0F, 0.0F, 1L, false, false, false, false, false, false, false, sig);
            if (sig.idleTriggered) {
                idleSeen = true;
                break;
            }
        }
        assertTrue(idleSeen);
    }

    @Test
    void navigatorStepFrozenHoldsPhysicsAnchorWhileApplyingOffset() {
        PetNavigator nav = new PetNavigator(10.0D, 64.0D, -5.0D,
                PetsRuntimeConfig.MovementConfig.DEFAULT,
                false, new BoundedAStar3D());
        nav.snapTo(10.0D, 64.0D, -5.0D, 90.0F, 5.0F);
        PetNavigator.NavStepResult out = new PetNavigator.NavStepResult();
        nav.stepFrozen(0.25D, 0.5D, -0.75D, out);
        assertEquals(10.0D, out.physicsX, 1.0e-6D);
        assertEquals(64.0D, out.physicsY, 1.0e-6D);
        assertEquals(-5.0D, out.physicsZ, 1.0e-6D);
        assertEquals(10.25D, out.renderX, 1.0e-6D);
        assertEquals(64.5D, out.renderY, 1.0e-6D);
        assertEquals(-5.75D, out.renderZ, 1.0e-6D);
        assertFalse(out.teleported);
    }

    static final class StubActionHost implements ActionHost {
        private final PetTemplateLoader.CompiledPetTemplate tpl;
        double ownerX;
        @org.jspecify.annotations.Nullable String lastActionId;
        int lastPriority;
        int visualUpdates;

        StubActionHost(EntityType type) {
            PetDefinition def = new PetDefinition("test", Component.text("Test"), "",
                    new PetDefinition.AppearanceSpec("mob", type, false, Map.of()),
                    new PetDefinition.VisualSpec(1.0D, 0.0D, 0.0D, 0.0D, 0.0D, null),
                    new PetDefinition.BehaviorSpec(true, 0.8F, 0.9F, List.of(), null),
                    PetDefinition.MovementOverride.NONE);
            this.tpl = new PetTemplateLoader.CompiledPetTemplate(def, PetTemplateLoader.AppearanceKind.MOB,
                    null, null, null, Map.of(), new PetTemplateLoader.RenderOptions(
                    new PetTemplateLoader.DisplayOptions(Display.Billboard.FIXED, ItemDisplay.ItemDisplayTransform.FIXED, 2, null, true, false, null),
                    new PetTemplateLoader.ArmorStandOptions(true, true, null), PetAppearanceCompiler.DisplayAssets.NONE), WeightedPool.EMPTY);
        }

        @Override public ActivePet pet() { return null; }
        @Override public PetTemplateLoader.CompiledPetTemplate template() { return tpl; }
        @Override public SceneHandle scene() { return null; }
        @Override public PlayerSpatialService spatial() { return null; }
        @Override public PetsVisualConfig visualConfig() { return new PetsVisualConfig(PetsVisualConfig.InteractionConfig.DEFAULT, PetsVisualConfig.NametagConfig.DEFAULT, PetsVisualConfig.VisualConfig.DEFAULT); }
        @Override public ActionCoordinator actions() { throw new UnsupportedOperationException(); }
        @Override public UUID worldId() { return UUID.randomUUID(); }
        @Override public double renderX() { return 0.0D; }
        @Override public double renderY() { return 64.0D; }
        @Override public double renderZ() { return 0.0D; }
        @Override public double ownerX() { return ownerX; }
        @Override public double ownerZ() { return 0.0D; }
        @Override public float baseBodyYaw() { return 0.0F; }
        @Override public float basePitch() { return 0.0F; }
        @Override public void applyVisualOverrides(ActionVisualState state) { visualUpdates++; }
        @Override public void notifyActionState(@org.jspecify.annotations.Nullable String id, int priority) {
            lastActionId = id;
            lastPriority = priority;
        }
        @Override public boolean fireActionStart(String id, PetAction.Category cat) { return true; }
        @Override public void fireActionEnd(String id, PetAction.StopReason reason) {}
    }

    @Test
    void spiFailureEndsExactlyOneInstanceAndReleasesState() {
        var host = new StubActionHost(EntityType.ALLAY);
        var machine = new ActionStateMachine(host);
        var stops = new java.util.concurrent.atomic.AtomicInteger();
        var action = new PetAction() {
            public String id() { return "external"; }
            public Category category() { return Category.EMOTE; }
            public int durationTicks() { return 10; }
            public void onTick(Context ctx) { throw new IllegalArgumentException("test"); }
            public void onEnd(Context ctx, StopReason reason) {
                stops.incrementAndGet();
                throw new IllegalStateException("broken extension");
            }
        };
        assertEquals(PetAction.Result.STARTED, machine.startSpi(action));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> machine.tick(new ActionStateMachine.FrameOutput()));
        machine.stop(PetAction.StopReason.DESPAWNED);
        assertFalse(machine.isRunning());
        assertEquals(1, stops.get());
    }

    @Test
    void restingFlightSkipsOnlyUnchangedFramesAndKeepsAbsoluteBobbingTime() {
        var nav = new PetNavigator(1, 65.35, 0, PetsRuntimeConfig.MovementConfig.DEFAULT,
                false, new BoundedAStar3D());
        var out = new PetNavigator.NavStepResult();
        var world = UUID.randomUUID();
        nav.snapTo(1, 65.35, 0, 90, SpringMover.computePitchTo(1, 65.35, 0, 0, 65, 0));
        nav.publish(FlightSpace.empty(new FlightSpace.Request(world, 1, 65, 0, 3, 0.5, 1, 1)), 2);
        for (int t = 2; t <= 20; t++) {
            assertTrue(nav.step(t, 0, 2, 0, 65, 0, 0, false, 0, 0, 0, out));
        }
        nav.publish(FlightSpace.empty(new FlightSpace.Request(world, 1, 65, 0, 3, 0.5, 1, 20)), 21);
        assertTrue(nav.step(21, 0, 2, 0, 65, 0, 0, false, 0, 0, 0, out));
        assertTrue(nav.isIdle());
        assertTrue(nav.step(22, 0, 2, 0, 65, 0, 0, false, 0, 0, 0, out));
        assertFalse(nav.step(23, 0, 2, 0, 65, 0, 0, false, 0, 0, 0, out));
        assertTrue(nav.step(24, 0, 2, 0, 65, 0, 0, false, 0, 0, 0, out));
        var bob = PetsRuntimeConfig.MovementConfig.DEFAULT.bobbing();
        assertEquals(65.35 + bob.amplitude() * Math.sin(24 * bob.frequency()), out.renderY, 1e-4);
        assertTrue(nav.step(25, 0, 2, 0, 65, 0, 45, false, 0, 0, 0, out));
        assertTrue(nav.step(26, 0, 1, 0, 65, 0, 45, false, 0, 0, 0, out));
        assertTrue(nav.step(27, 0, 2, 0, 65, 0, 45, false, 0, 0, 0, out));
        nav.stepFrozen(1, 0, 0, out);
        assertTrue(nav.step(29, 0, 2, 0, 65, 0, 45, false, 0, 0, 0, out));
        assertTrue(nav.step(31, 0, 2, 0, 65.5, 0, 45, false, 0, 0, 0, out));
        assertTrue(out.physicsY > 65.35);
        assertTrue(nav.step(33, 0, 2, 100, 65.5, 0, 45, false, 0, 0, 0, out));
        assertEquals(100, nav.sample(33, world, 0.5, 1).x());
    }

    @Test
    void staggeredHoverMatchesContinuousPhysicsThroughResamplingAndWakeup() {
        var world = UUID.randomUUID();
        var search = new BoundedAStar3D();
        var movement = PetsRuntimeConfig.MovementConfig.DEFAULT;
        var baseline = new PetNavigator(1, 65.35, 0, movement, false, search);
        var staggered = new PetNavigator(1, 65.35, 0, movement, false, search);
        var expected = new PetNavigator.NavStepResult();
        var actual = new PetNavigator.NavStepResult();
        for (var nav : java.util.List.of(baseline, staggered)) {
            nav.snapTo(1, 65.35, 0, 90, SpringMover.computePitchTo(1, 65.35, 0, 0, 65, 0));
        }
        int skipped = 0;
        for (int t = 1; t <= 400; t++) {
            boolean suppress = t == 241;
            double x = t >= 280 ? 6 : 0;
            if (t == 250) {
                baseline.setShoulderFollow(true);
                staggered.setShoulderFollow(true);
            }
            assertTrue(baseline.step(t, 8, 1, x, 65, 0, 0, suppress, 0, 0, 0, expected));
            boolean advanced = staggered.step(t, 8, 4, x, 65, 0, 0, suppress, 0, 0, 0, actual);
            assertEquals(expected.physicsX, staggered.physicsX());
            assertEquals(expected.physicsY, staggered.physicsY());
            assertEquals(expected.physicsZ, staggered.physicsZ());
            var request = baseline.sample(t, world, 0.5, 1);
            if (!advanced) {
                assertNull(request);
                assertTrue(t > 20 && t != 241 && t != 250 && t != 280 && (t + 1) % 4 != 0);
                skipped++;
                continue;
            }
            assertEquals(expected.renderY, actual.renderY);
            assertEquals(expected.bodyYaw, actual.bodyYaw);
            assertEquals(expected.pitch, actual.pitch);
            assertEquals(request, staggered.sample(t, world, 0.5, 1));
            if (request != null) {
                var sample = FlightSpace.empty(request);
                baseline.publish(sample, t);
                staggered.publish(sample, t);
            }
        }
        assertTrue(skipped > 120);
    }

    @Test
    void recoveryWaitsForRemoteSnapshotAndRejectsLateOrUnrelatedMasks() {
        var nav = new PetNavigator(0, 64, 0, PetsRuntimeConfig.MovementConfig.DEFAULT,
                false, new BoundedAStar3D());
        nav.snapTo(0, 64, 0, 0, 0);
        var out = new PetNavigator.NavStepResult();
        var world = UUID.randomUUID();
        nav.publish(FlightSpace.empty(new FlightSpace.Request(world, 0, 64, 0, 3, 0.5, 1, 1)), 2);
        nav.step(2, 1, 1, 512, 65.6, 0, 0, false, 0, 0, 0, out);
        assertFalse(out.teleported);
        var target = nav.sample(2, world, 0.5, 1);
        assertEquals(512, target.x());
        assertEquals(3, target.radius());
        nav.publish(FlightSpace.empty(target), 22);
        assertNotNull(nav.sample(3, world, 0.5, 1));
        nav.publish(FlightSpace.empty(target), 3);
        nav.publish(FlightSpace.empty(new FlightSpace.Request(world, 0, 64, 0, 3, 0.5, 1, 1)), 2);
        nav.step(3, 1, 1, 512, 65.6, 0, 0, false, 0, 0, 0, out);
        assertTrue(out.teleported);
        assertTrue(out.physicsX > 508);
    }

    @Test
    void triggersAcceptPriorityKeySustainedDisplayGyroDoesNotOverflowAndRejectedBacksOff() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        var cat = ActionDslCompiler.compilePack(Map.of(
                "triggers.yml", YamlLoader.parseString("""
                        reactions:
                          enabled: true
                          sustained:
                            sleep: { enabled: true, hold-ticks: 1, actions: 'gyro_loop' }
                          impulses:
                            jump: { enabled: true, priority: 55, cooldown-ticks: 10, actions: 'gyro_loop' }
                        """),
                "gyro.yml", YamlLoader.parseString("""
                        actions:
                          gyro_loop:
                            duration: 0
                            motion:
                              - { type: display_gyro, pulse-amp: 0.2, turns: 1 }
                        """)
        ), 1L, diag);
        assertEquals(0, diag.errorCount(), diag::formatReport);
        assertEquals(0, diag.warningCount(), diag::formatReport);
        assertEquals(55, cat.triggers().reactions().impulses().jump().priority());

        // Rejected sustained signal backs off instead of retrying every tick
        OwnerGestureDetector detector = new OwnerGestureDetector();
        var sig = new OwnerGestureDetector.TriggerSignal();
        detector.step(cat.triggers(), 0, 64, 0, 0, 0, 0, false, false, false, false, false, false, false, sig);
        detector.step(cat.triggers(), 0, 64, 0, 0, 0, 0, false, false, false, false, true, false, false, sig);
        assertEquals("gyro_loop", sig.startActionId);
        detector.rejected(sig);
        detector.step(cat.triggers(), 0, 64, 0, 0, 0, 0, false, false, false, false, true, false, false, sig);
        assertNull(sig.startActionId);

        // Moving owner within radius=3 snapshot still teleports immediately
        var nav = new PetNavigator(0, 64, 0, PetsRuntimeConfig.MovementConfig.DEFAULT,
                false, new BoundedAStar3D());
        nav.snapTo(0, 64, 0, 0, 0);
        var world = UUID.randomUUID();
        var out = new PetNavigator.NavStepResult();
        nav.publish(FlightSpace.empty(new FlightSpace.Request(world, 100, 65, 100, 3, 0.5, 1, 5)), 5);
        nav.step(6, 0, 1, 101.2, 65.6, 99.4, 0, false, 0, 0, 0, out);
        assertTrue(out.teleported);
    }
}
