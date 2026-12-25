package com.aether.core.execution;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.registry.AetherRegistry;
import com.aether.core.registry.AssetKey;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies pure Java {@code com.aether.core.execution} context slots, condition optimization,
 * {@code when}/{@code switch} multi-way dispatch, continuation delays, and cancellation.
 */
final class ExecutionEngineTest {

    @Test
    void contextSchemaSupportsTypedSlotsChainResolversParentFallbackAndLazyVars() {
        ContextSchema.Builder builder = ContextSchema.builder();
        ContextKey<String> actorKey = builder.register("actor", "test:actor", (v, field, qual) -> {
            if ("name".equals(field)) {
                return qual != null ? qual + ":" + v : v;
            }
            return null;
        });
        ContextSchema schema = builder.build();

        ExecutionContext root = ExecutionContext.create(schema)
                .withFallbackParams(Map.of("arg.mode", "fast")::get);
        root.set(actorKey, "Alice");
        assertFalse(root.hasLocalVars());
        assertEquals("Alice", root.get(actorKey));
        assertEquals("Alice", root.resolveParam("actor.name"));
        assertEquals("vip:Alice", root.resolveParam("actor@vip.name"));
        assertEquals("fast", root.resolveParam("arg.mode"));

        ExecutionContext child = root.child();
        assertEquals("Alice", child.get(actorKey));
        assertEquals("fast", child.resolveParam("arg.mode"));
        child.setVar("step", "2");
        assertTrue(child.hasLocalVars());
        assertFalse(root.hasLocalVars());
        assertEquals("2", child.resolveParam("var.step"));
        assertNull(root.resolveParam("var.step"));
    }

    @Test
    void conditionOptimizerFoldsReordersAndSupportsCustomConditionHolders() {
        AetherRegistry<ConditionType> conditions = AetherRegistry.create("conditions");
        AssetKey extKey = AssetKey.parse("ext:vip");
        conditions.register(extKey, new ConditionType() {
            @Override public AssetKey id() { return extKey; }
            @Override public int estimatedCost() { return 2; }
            @Override public boolean test(ExecutionContext ctx, CompiledArgs args) {
                return "gold".equals(args.string("tier", ctx));
            }
        });

        assertSame(ConditionExpr.ALWAYS_TRUE, ConditionExpr.parse("4 + 1 == 5 && !false"));
        assertSame(ConditionExpr.ALWAYS_FALSE, ConditionExpr.parse("false && %vault_bal% > 0"));

        ConfigDiagnostics diag = new ConfigDiagnostics();
        ConditionExpr custom = ConditionExpr.codec(conditions).decode(
                YamlLoader.parseString("c:\n  type: 'ext:vip'\n  tier: '{var.tier}'\n").asNode().entries().get("c"),
                diag
        );
        assertFalse(diag.hasErrors(), diag::formatReport);

        ExecutionContext ctx = ExecutionContext.create().withPermissions(Set.of("a.b")::contains);
        ctx.setVar("tier", "gold");
        assertTrue(custom.test(ctx));
        ctx.setVar("tier", "silver");
        assertFalse(custom.test(ctx));

        ConditionType fallback = ConditionType.alwaysFalse(AssetKey.parse("ext:missing"));
        assertFalse(fallback.test(ctx, CompiledArgs.EMPTY));
        assertEquals(0, fallback.estimatedCost());

        AtomicInteger placeholderCalls = new AtomicInteger();
        ExecutionContext costCtx = ExecutionContext.create()
                .withFallbackParams(Map.of("flag", "false")::get)
                .withPlaceholders(tok -> {
                    placeholderCalls.incrementAndGet();
                    return "100";
                });
        ConditionExpr reordered = ConditionExpr.parse("%vault_bal% >= 50 && {flag} == true");
        assertFalse(reordered.test(costCtx));
        assertEquals(0, placeholderCalls.get());
    }

    @Test
    void actionProgramRunsSwitchSingleEvalBranchVarsDelayReturnUiAndCancel() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        ActionProgram prog = ActionParser.core().programCodec().decode(
                YamlLoader.parseString("""
                        steps:
                          - "set: count 1"
                          - "inc: count 4;0;10"
                          - "toggle: enabled"
                          - when: "{click.type}"
                            cases:
                              LEFT, SHIFT_LEFT:
                                - "player: say left-{var.count}-{var.enabled}"
                              RIGHT:
                                - "console: say right"
                            default:
                              - "message: default-{click.type}"
                          - condition: "{var.count} == 5"
                            actions:
                              - "delay: 2"
                              - "message: resumed"
                              - "return"
                              - "message: unreachable"
                            deny:
                              - "message: denied"
                        """).asNode().entries().get("steps"),
                diag
        );
        assertFalse(diag.hasErrors(), diag::formatReport);

        AtomicInteger evalCount = new AtomicInteger();
        ExecutionContext ctx = ExecutionContext.create().withFallbackParams(k -> {
            if ("click.type".equals(k)) {
                evalCount.incrementAndGet();
                return "SHIFT_LEFT";
            }
            return null;
        });

        RecordingRuntime rt = new RecordingRuntime();
        assertEquals(ActionOutcome.SUSPENDED, prog.execute(ctx, rt));
        assertEquals(1, evalCount.get(), "when/switch source must be evaluated only once");
        assertEquals(List.of("player:say left-5-true"), rt.events);
        assertEquals(1, rt.delayed.size());
        assertEquals(0, rt.completions.size());

        rt.delayed.removeFirst().run();
        assertEquals(List.of("player:say left-5-true", "msg:resumed"), rt.events);
        assertEquals(List.of(ActionOutcome.RETURNED), rt.completions);

        // Verify fallback branch & cancellation stop
        ctx.cancel();
        RecordingRuntime cancelledRt = new RecordingRuntime();
        assertEquals(ActionOutcome.CANCELLED, prog.execute(ctx, cancelledRt));
        assertTrue(cancelledRt.events.isEmpty());
        assertEquals(List.of(ActionOutcome.CANCELLED), cancelledRt.completions);
    }

    @Test
    void actionParserRejectsAmbiguousSwitchDuplicateKeysAndSuggestsTypos() {
        ConfigDiagnostics bad = new ConfigDiagnostics();
        ActionParser.core().programCodec().decode(
                YamlLoader.parseString("""
                        steps:
                          - condition: "true"
                            when: "{a}"
                            cases:
                              X: ["message: x"]
                          - switch: "{b}"
                            cases:
                              A, B: ["message: first"]
                              B: ["message: dup"]
                          - "messge: typo"
                        """).asNode().entries().get("steps"),
                bad
        );
        String report = bad.formatReport();
        assertTrue(bad.hasErrors(), report);
        assertTrue(report.contains("Cannot combine 'condition' with 'when'/'switch'"), report);
        assertTrue(report.contains("Duplicate when/switch case key 'B'"), report);
        assertTrue(report.contains("Did you mean 'message'?"), report);
    }

    @Test
    void strictIntegerParsingSoundKeysAndMultiLevelContextWalkWork() {
        assertEquals(Long.valueOf(Long.MAX_VALUE), ConditionExpr.parseStrictLongOrNull("9223372036854775807"));
        assertEquals(Long.valueOf(Long.MIN_VALUE), ConditionExpr.parseStrictLongOrNull("-9223372036854775808"));
        assertEquals(Long.valueOf(0L), ConditionExpr.parseStrictLongOrNull("-0"));
        assertNull(ConditionExpr.parseStrictLongOrNull("9223372036854775808"));
        assertNull(ConditionExpr.parseStrictLongOrNull("-9223372036854775809"));
        assertNull(ConditionExpr.parseStrictLongOrNull("+5"));
        assertNull(ConditionExpr.parseStrictLongOrNull("-"));
        assertNull(ConditionExpr.parseStrictLongOrNull(""));
        assertEquals(Long.valueOf(2_147_483_648L), ConditionExpr.parseStrictLongOrNull("2147483648"));
        assertNull(ConditionExpr.parseStrictInt("2147483648"));
        assertEquals(Integer.valueOf(Integer.MIN_VALUE), ConditionExpr.parseStrictInt("-2147483648"));

        assertEquals(AssetKey.of("minecraft", "ui.button.click"), ActionArgParsers.parseSoundKeyOrNull(" UI.Button.Click "));
        assertEquals(AssetKey.of("custom", "sfx/hit"), ActionArgParsers.parseSoundKeyOrNull("Custom:Sfx/Hit"));
        assertNull(ActionArgParsers.parseSoundKeyOrNull(":bad"));
        assertNull(ActionArgParsers.parseSoundKeyOrNull("bad:"));
        assertNull(ActionArgParsers.parseSoundKeyOrNull("a:b:c"));
        assertNull(ActionArgParsers.parseSoundKeyOrNull("   "));
        assertThrows(NullPointerException.class, () -> ActionArgParsers.parseSoundKeyOrNull(null));

        ExecutionContext root = ExecutionContext.create().withFallbackParams(Map.of("env", "prod")::get);
        root.setVar("shared", "root-val");
        root.setVar("shadow", "from-root");
        ExecutionContext mid = root.child();
        mid.setVar("shadow", null);
        ExecutionContext leaf = mid.child();
        assertEquals("root-val", leaf.getVar("shared"));
        assertNull(leaf.getVar("shadow"));
        assertEquals("prod", leaf.resolveParam("env"));
        root.cancel();
        assertTrue(leaf.isCancelled());
        assertThrows(NullPointerException.class, () -> leaf.getVar(null));
        assertThrows(NullPointerException.class, () -> leaf.resolveParam((String) null));
    }

    private static final class RecordingRuntime implements ActionRuntime {
        final List<String> events = new ArrayList<>();
        final List<Runnable> delayed = new ArrayList<>();
        final List<ActionOutcome> completions = new ArrayList<>();

        @Override public void runPlayerCommand(ExecutionContext ctx, CompiledText cmd) { events.add("player:" + ctx.eval(cmd)); }
        @Override public void runConsoleCommand(ExecutionContext ctx, CompiledText cmd) { events.add("console:" + ctx.eval(cmd)); }
        @Override public void sendMessage(ExecutionContext ctx, CompiledText text) { events.add("msg:" + ctx.eval(text)); }
        @Override public void sendActionBar(ExecutionContext ctx, CompiledText text) { events.add("bar:" + ctx.eval(text)); }
        @Override public void showTitle(ExecutionContext ctx, ActionNode.Title t) { events.add("title:" + ctx.eval(t.title())); }
        @Override public void playSound(ExecutionContext ctx, ActionNode.Sound s) { events.add("sound:" + ctx.eval(s.keyExpr())); }
        @Override public void scheduleDelay(ExecutionContext ctx, long ticks, Runnable cont) { delayed.add(cont); }
        @Override public void onComplete(ExecutionContext ctx, ActionOutcome outcome) { completions.add(outcome); }
    }
}
