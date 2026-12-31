package com.aether.sky.addon.oneblock.rules;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockActions;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockMenus;
import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.pack.OneBlockPackLoader;
import com.aether.sky.addon.oneblock.runtime.OneBlockCommands;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.ConfigInterpolator;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Role.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;
import static org.junit.jupiter.api.Assertions.*;

final class OneBlockDemoTest {
    private static OneBlockRun run(OneBlockPack rules) {
        return new OneBlockRun(new OneBlockGame(new UUID(10, 42), new UUID(20, 42), rules, new OneBlockGame.Account()));
    }

    @Test
    void dialogTranslationAndBindings() {
        var root = Path.of("src/main/resources");
        var fields = OneBlockMenus.args(run(OneBlockExamples.FULL).game);
        for (String locale : List.of("zh_cn", "en_us")) {
            var labels = YamlLoader.loadFile(root.resolve("lang/" + locale + "/views.yml"));
            var options = new YamlLoadOptions(ConfigInterpolator.of(k -> labels.string(k, null)), true);
            for (String id : List.of(OneBlockMenus.VIEW)) {
                String path = "views/dialogs/" + id + ".yml";
                var diag = new ConfigDiagnostics();
                var yaml = YamlLoader.loadFile(id, root.resolve(path), options, diag);
                diag.throwIfErrors(locale + "/" + id);
                assertInstanceOf(DialogTemplate.class, ViewTemplates.parse(yaml));
                var matcher = java.util.regex.Pattern.compile("\\{arg\\.(ob_\\w+)}").matcher(OneBlockExamples.text(path));
                while (matcher.find()) assertTrue(fields.containsKey(matcher.group(1)), matcher.group(1));
            }
        }
    }

    @Test
    void wholeRevisionChangesPricesStagesAndSwitchesAndRollsBack(@TempDir Path dir) throws Exception {
        var mode = new AtomicReference<>("default:full_challenge");
        var changes = new AtomicInteger();
        var pack = new OneBlockPackLoader(dir, n -> getClass().getResourceAsStream("/" + n), null, mode::get, changes::incrementAndGet);
        var before = pack.get();
        var run = run(before);
        var j = run.game;
        j.set(RANK, 6);
        j.resetCycle();
        j.set(COINS, 1234);
        j.write(j.rules.symbols.slot("state.overclock__overclock.normal"), 2);
        var buff = new Choice(Action.STATE, 1, 0, OVERWORLD, "buff__tonic");
        assertTrue(OneBlockActions.quote(j, buff).contains("900"));
        edit(dir, "buff", "900 * ctx.level", "123 * ctx.level");
        edit(dir, "../presets/full_challenge", "use: \"default:overclock\", enabled: true", "use: \"default:overclock\", enabled: false");
        edit(dir, "progression", "linear: 4850", "linear: 100");
        edit(dir, "supplies", "material: GRAVEL", "material: TORCH");
        var rollback = pack.prepareReload();
        rollback.commit();
        assertSame(before, pack.get());
        rollback.rollback();
        rollback.abort();
        assertEquals(0, changes.get());
        var success = pack.prepareReload();
        success.commit();
        success.afterCommit();
        assertEquals(1, changes.get());
        assertNotSame(before, pack.get());
        assertFalse(run.accepts(pack.get(), Action.STATE));
        long oldGoal = j.required();
        assertTrue(run.align(pack.get()));
        assertTrue(j.required() < oldGoal);
        assertNotSame(before.supplies, j.rules.supplies);
        assertFalse(j.rules.mechanics.modes.containsKey("overclock__overclock"));
        assertEquals(0, j.value("state.overclock__overclock.normal"));
        assertTrue(OneBlockActions.quote(j, buff).contains("123"));
        assertTrue(OneBlockDecisions.apply(j, buff));
        assertEquals(1111, j.get(COINS));
        assertFalse(OneBlockDecisions.apply(j, new Choice(Action.STATE, 2, 500, OVERWORLD, "overclock__overclock")));
        mode.set("default:vanilla");
        var vanilla = pack.prepareReload();
        vanilla.commit();
        vanilla.afterCommit();
        assertTrue(run.align(pack.get()));
        assertTrue(j.vanilla());
        assertFalse(j.rules.commands.contains("rebirth"));
    }

    private static String location(String group) {
        if (group.startsWith("../")) return "packs/default/" + group.substring(3) + ".yml";
        return "packs/default/" + OneBlockExamples.gamePath(group);
    }

    private static void edit(Path dir, String group, String from, String to) throws Exception {
        Path path = dir.resolve(location(group));
        String original = Files.readString(path);
        assertTrue(original.contains(from), from);
        Files.writeString(path, original.replace(from, to));
    }

    @Test
    void invalidOddsUnknownKeysAndDanglingPhaseDoNotPublish(@TempDir Path dir) throws Exception {
        var pack = new OneBlockPackLoader(dir, n -> getClass().getResourceAsStream("/" + n), null,
                () -> "default:full_challenge", () -> fail("bad revision published"));
        var before = pack.get();
        for (String[] error : new String[][]{
                {"pity", "min: 1", "min: 221"}, {"portal", "x: 4", "x: 65"},
                {"buff", "cost:", "pricce:"}, {"progression", "plains", "unknown"},
                {"jackpot", "max: 1", "max: 0.01"}, {"portal", "- 48", "- 50"},
                {"gear", "- 38000", "- -1"}, {"dungeons", "PILLAGER", "ENDER_DRAGON"}}) {
            edit(dir, error[0], error[1], error[2]);
            assertThrows(RuntimeException.class, pack::prepareReload, error[0]);
            assertSame(before, pack.get());
            Files.writeString(dir.resolve(location(error[0])), OneBlockExamples.text(location(error[0])));
        }
    }

    @Test
    void individualSwitchesPreserveSoloProgressAndBoundedIteration() {
        String file = "presets/full_challenge.yml";
        var mounts = OneBlockExamples.files().get(file).section("mounts");
        assertEquals(37, mounts.keys().size());
        for (String feature : mounts.keys()) {
            var files = OneBlockExamples.files();
            files.put(file, files.get(file).withValue("mounts." + feature + ".enabled", false));
            var rules = OneBlockExamples.rules("full_challenge", files);
            assertFalse(rules.mounts.contains(feature));
            var j = run(rules).game;
            if (feature.equals("collections")) {
                assertFalse(rules.mechanics.recipes.containsKey("collections__melt"));
                assertFalse(rules.mechanics.recipes.containsKey("collections__distill"));
            }
            if (feature.equals("progression")) {
                assertTrue(j.vanilla());
                continue;
            }
            for (int i = 0; i <= 10; i++) {
                int allowance = 200000;
                while (!j.ready() && allowance-- > 0) {
                    OneBlockPipeline.mine(j, j.get(OW) >= j.overworld() && j.get(NE) < j.nether() ? NETHER : OVERWORLD);
                }
                assertTrue(j.ready(), feature);
                if (i == 6 && !feature.equals("portal")) assertTrue(j.value("event.portal__fragments.earned") >= 48, feature);
                if (feature.equals("dungeons")) upgradeWithoutTrials(j);
                assertTrue(OneBlockDecisions.apply(j, new Choice(Action.REBIRTH, 1, 0, OVERWORLD)));
            }
            if (feature.equals("dungeons")) {
                assertEquals(4, j.value("upgrade.gear__sets"));
                assertTrue(OneBlockDecisions.apply(j, new Choice(Action.UPGRADE, 1, 0, OVERWORLD, "collections__wish_crown")));
                assertTrue(OneBlockDecisions.apply(j, new Choice(Action.UPGRADE, 1, 0, OVERWORLD, "collections__forge_crown")));
            }
        }
    }

    private static void upgradeWithoutTrials(OneBlockGame j) {
        OneBlockDecisions.apply(j, new Choice(Action.CLAIM, 0, 0, OVERWORLD));
        OneBlockDecisions.apply(j, new Choice(Action.UPGRADE, 0, 0, OVERWORLD, "gear__sets"));
    }

    @Test
    void lowerGoalSettlesNewlyCrossedActsOnceWithoutAnotherBreak() {
        var run = run(OneBlockExamples.FULL);
        var j = run.game;
        j.set(RANK, 2);
        j.resetCycle();
        j.set(PROGRESS, 9000);
        j.set(ACT, 4);
        j.set(CLAIMED, 4);
        j.write(j.rules.symbols.slot("state.shiny__shine"), 1);
        j.write(j.rules.symbols.slot("state.affix__strong"), 1);
        var files = OneBlockExamples.files();
        String progression = OneBlockExamples.gamePath("progression");
        files.put(progression, files.get(progression).withValue("math.constants.linear", 100));
        var rules = OneBlockExamples.rules("full_challenge", files);
        assertTrue(run.align(rules));
        assertEquals(2, j.get(DUE));
        assertEquals(0, j.value("state.affix__strong"));
        assertEquals(0, j.value("state.shiny__shine"));
        assertTrue(run.align(OneBlockExamples.FULL));
        assertTrue(run.align(rules));
        assertEquals(2, j.get(DUE));
    }

    @Test
    void restoreChallengeAfterLoggingInWithProgressionTemporarilyOff() {
        var before = run(OneBlockExamples.FULL);
        before.game.set(RANK, 7);
        before.game.resetCycle();
        before.game.write(before.game.rules.symbols.slot("asset.default__0_nether_key"), 1);
        assertTrue(OneBlockDecisions.apply(before.game, new Choice(Action.CHALLENGE, 0, 0, NETHER, "realms__fissure")));
        var snapshot = before.snapshot(before.game);
        var restored = run(OneBlockExamples.VANILLA);
        OneBlockGame.restore(restored.game.account, snapshot.profile());
        restored.load(snapshot.state(), snapshot.anchors());
        assertFalse(restored.mineable(OneBlockExamples.VANILLA, NETHER));
        assertTrue(restored.align(OneBlockExamples.FULL));
        assertTrue(restored.game.inRealm(NETHER));
        assertTrue(restored.mineable(OneBlockExamples.FULL, NETHER));
        assertEquals(0, restored.game.value("asset.default__0_nether_key"));
    }

    @Test
    void reloadWhilePaidOrHoldingLootPinsThatRunUntilCompleted() {
        var run = run(OneBlockExamples.FULL);
        var j = run.game;
        j.set(RANK, 7);
        j.resetCycle();
        j.write(j.rules.symbols.slot("asset.default__0_ticket"), 1);
        assertTrue(OneBlockDecisions.apply(j, new Choice(Action.CHALLENGE, 0, 0, END, "dungeons__ruin")));
        j.write(j.rules.symbols.slot("state.overclock__overclock.normal"), 1);
        j.write(j.rules.symbols.slot("state.overclock__overclock.budget"), 500);
        assertTrue(run.align(OneBlockExamples.LOOP));
        assertEquals(0, j.value("state.overclock__overclock.budget"));
        assertEquals(0, j.value("state.overclock__overclock.normal"));
        assertSame(OneBlockExamples.FULL, j.rules);
        assertTrue(run.accepts(OneBlockExamples.LOOP, Action.ABANDON));
        assertFalse(run.accepts(OneBlockExamples.LOOP, Action.UPGRADE));
        assertFalse(run.mineable(OneBlockExamples.LOOP, OVERWORLD));
        assertFalse(run.align(OneBlockExamples.LOOP));
        for (int k = 1; k <= 3; k++) assertTrue(OneBlockDecisions.apply(j, new Choice(Action.WAVE, k, 0, END)));
        var live = run.anchor(OVERWORLD);
        live.updateContainerState(0, new byte[]{5});
        assertFalse(run.align(OneBlockExamples.LOOP));
        assertArrayEquals(new byte[]{5}, live.containerBlob());
        assertTrue(run.mineable(OneBlockExamples.LOOP, OVERWORLD));
        assertFalse(run.mineable(OneBlockExamples.LOOP, NETHER));
        live.advanceStage();
        assertTrue(run.align(OneBlockExamples.LOOP));
        assertEquals(1, j.get(CLEARS));
        assertEquals(0, j.value("asset.default__0_ticket"));
        assertTrue(j.get(COINS) > 0);
    }

    @Test
    void closingAnEncounterPreservesItsEarnedBaseClaimWithoutNewBets() {
        var run = run(OneBlockExamples.FULL);
        var j = run.game;
        j.write(j.rules.symbols.slot("event.greedy__greedy.pool"), 2);
        assertTrue(run.align(OneBlockExamples.LOOP));
        assertNull(OneBlockCommands.parse(j.rules, "use greedy bet".split(" "), OVERWORLD));
        assertTrue(OneBlockDecisions.apply(j, new Choice(Action.CLAIM, 0, 0, OVERWORLD)));
        assertEquals(1200, j.get(COINS));
        assertFalse(OneBlockDecisions.apply(j, new Choice(Action.CLAIM, 0, 0, OVERWORLD)));
    }
}
