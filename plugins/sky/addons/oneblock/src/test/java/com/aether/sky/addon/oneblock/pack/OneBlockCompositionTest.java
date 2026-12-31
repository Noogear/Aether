package com.aether.sky.addon.oneblock.pack;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions;
import com.aether.sky.addon.oneblock.game.OneBlockEntries;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockMenus;
import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.runtime.OneBlockCommands;
import com.aether.sky.addon.oneblock.storage.OneBlockLedgerTest;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Stat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Role.OVERWORLD;
import static org.junit.jupiter.api.Assertions.*;

final class OneBlockCompositionTest {
    private static final String PRESET = "packs/harbor/presets/tide.yml";
    private static final String DOCK = "packs/harbor/games/dock.yml";
    private static final String PEARL = "asset.harbor__0_pearl";
    private static final String REMAINDER = "asset.pier__digs__remainder";

    private static OneBlockPackLoader install(Path dir) throws Exception {
        Path root = Path.of("src/test/resources/tide");
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path path = dir.resolve(root.relativize(file));
                Files.createDirectories(path.getParent());
                Files.copy(file, path);
            }
        }
        return new OneBlockPackLoader(dir, p -> fail(p), null, () -> "harbor:tide", () -> {});
    }

    private static OneBlockPack reload(OneBlockPackLoader loader) throws Exception {
        var change = loader.prepareReload();
        change.commit();
        change.afterCommit();
        return loader.get();
    }

    private static void mine(OneBlockRun run, int count) {
        for (int i = 0; i < count; i++) run.anchor(OVERWORLD).advanceStage();
    }

    private static boolean use(OneBlockLedgerTest.Fixture db, OneBlockRun run, String command) {
        var choice = OneBlockEntries.parse(run.game.rules.entries, ("use " + command).split(" "), OVERWORLD);
        assertNotNull(choice);
        return db.store.decide(run, choice).join();
    }

    @Test
    void standaloneThroughTwoPaidTrialsAndOptionalCrossGameLink(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        voyage(dir, loader.get(), 2);
        var file = dir.resolve(PRESET);
        Files.writeString(file, Files.readString(file).replace("enabled: false", "enabled: true"));
        voyage(Files.createDirectory(dir.resolve("bonus")), reload(loader), 4);
    }

    private static void voyage(Path dir, OneBlockPack pack, int expected) {
        assertTrue(pack.commands.contains("use"));
        assertNull(OneBlockEntries.parse(pack.entries, "use pier store 17".split(" "), OVERWORLD));
        try (var db = new OneBlockLedgerTest.Fixture(dir, pack)) {
            var run = db.join(db.first, UUID.randomUUID());
            var j = run.game;
            mine(run, 7);
            assertEquals(2, j.value(PEARL));
            assertFalse(use(db, run, "sailing start"));
            assertEquals(2, j.value(PEARL));
            mine(run, 1);
            assertEquals(4, j.value(PEARL));
            assertTrue(use(db, run, "pier store 1"));
            assertFalse(use(db, run, "pier store 1"));
            assertEquals(0, j.value(PEARL));
            assertTrue(use(db, run, "pier take 1"));
            assertFalse(use(db, run, "pier take 1"));
            for (int attempt = 0; attempt < 2; attempt++) {
                assertTrue(use(db, run, "sailing start"));
                assertFalse(use(db, run, "sailing start"));
                mine(run, 3);
                assertNull(j.expedition);
            }
            assertEquals(14, j.get(Stat.LIFETIME));
            assertEquals(expected, j.value(PEARL));
            assertEquals(1, j.value("asset.harbor__0_flag"));
            assertEquals(2, j.value(REMAINDER));
            assertEquals(0, j.value("asset.sailing__victories__remainder"));
        }
    }

    @Test
    void requiredReceiverFreezesCountersAndRunParametersSurviveRestart(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var j = new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), loader.get(), new OneBlockGame.Account());
        var run = new OneBlockRun(j);
        mine(run, 3);
        var file = dir.resolve(DOCK);
        String original = Files.readString(file);
        Files.writeString(file, original.replace("wages:\n    use:", "wages:\n    enabled: false\n    use:"));
        assertTrue(run.align(reload(loader)));
        mine(run, 4);
        assertEquals(3, j.value(REMAINDER));
        assertEquals(0, j.value(PEARL));
        Files.writeString(file, original);
        var preset = dir.resolve(PRESET);
        Files.writeString(preset, Files.readString(preset).replace("interval: 4", "interval: 2"));
        var restored = new OneBlockGame(j.island, j.player, reload(loader), new OneBlockGame.Account());
        restored.restoreRun(j.runBytes());
        OneBlockPipeline.mine(restored, OVERWORLD);
        assertEquals(0, restored.value(REMAINDER));
        assertEquals(2, restored.value(PEARL));
        restored.resetCycle();
        OneBlockPipeline.mine(restored, OVERWORLD);
        OneBlockPipeline.mine(restored, OVERWORLD);
        assertEquals(4, restored.value(PEARL));
    }

    @Test
    void invalidEdgesAndMissingDependenciesKeepPublishedRevision(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var before = loader.get();
        for (String[] change : new String[][]{
                {PRESET, "interval: 4", "interval: 0"},
                {PRESET, "harbor:cargo", "harbor:pearl"},
                {DOCK, "wages.grant", "digs.feed"},
                {DOCK, "receive: {ref: param.stock}", "receive: {ref: param.token}"},
                {DOCK, "fields: {quantity: {type: int, min: 1, max: 16}}", "fields: true"},
                {DOCK, "to: wages.grant", "to: missing.grant"},
                {DOCK, "event.batches", "event.unknown"},
                {DOCK, "issue_wages:", "issue_wages:\n    delivery: optional"},
                {"packs/harbor/pack.yml", "requires: [kit]", "requires: []"},
                {"packs/kit/pack.yml", "[meter, credit, exchange]", "[meter, exchange]"},
                {"packs/kit/features/meter.yml", "delivery: required", "delivery: typo"},
                {"packs/kit/features/credit.yml", "scope: player", "scope: island"}
        }) {
            var path = dir.resolve(change[0]);
            String original = Files.readString(path);
            assertTrue(original.contains(change[1]), change[1]);
            Files.writeString(path, original.replace(change[1], change[2]));
            assertThrows(RuntimeException.class, loader::prepareReload, change[1]);
            assertSame(before, loader.get());
            Files.writeString(path, original);
        }
    }

    @Test
    void paidTrialReservesMandatoryOutputsButLeavesTheOptionalBonusLive(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var file = dir.resolve(PRESET);
        Files.writeString(file, Files.readString(file)
                .replace("progress >= 8", "progress == 8")
                .replace("clears_per_flag: 2", "clears_per_flag: 1")
                .replace("enabled: false", "enabled: true")
                .replace("active-when: \"world.overworld\"", "active-when: \"world.overworld.progress <= 8\""));
        var voyage = dir.resolve("packs/harbor/games/voyage.yml");
        var original = Files.readString(voyage);
        Files.writeString(voyage, original.replace("honor:\n    use:", "honor:\n    enabled: false\n    use:"));
        try (var db = new OneBlockLedgerTest.Fixture(dir, reload(loader))) {
            var run = db.join(db.first, UUID.randomUUID());
            mine(run, 8);
            assertFalse(use(db, run, "sailing start"));
            assertEquals(4, run.game.value(PEARL));
            Files.writeString(voyage, original);
            db.rules = reload(loader);
            assertTrue(run.align(db.rules));
            assertTrue(use(db, run, "sailing start"));
            mine(run, 3);
            assertEquals(1, run.game.value("asset.harbor__0_flag"));
            assertEquals(2, run.game.value(PEARL));
            assertFalse(use(db, run, "sailing start"));
        }
    }

    @Test
    void paidTrialRestoresItsOriginalLinkPlanAfterReplacingThePack(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var id = UUID.randomUUID();
        try (var db = new OneBlockLedgerTest.Fixture(dir, loader.get())) {
            var run = db.join(db.first, id);
            mine(run, 8);
            assertTrue(use(db, run, "sailing start"));
            db.sessions.detachPlayer(id);
            var preset = dir.resolve(PRESET);
            Files.writeString(preset, Files.readString(preset)
                    .replace("goal: 3", "goal: 9").replace("clears_per_flag: 2", "clears_per_flag: 1"));
            db.rules = reload(loader);
            run = db.join(db.first, id);
            assertNotSame(db.rules, run.game.rules);
            assertEquals(3, run.game.get(Stat.LEFT));
            mine(run, 3);
            assertEquals(1, run.game.value("asset.sailing__victories__remainder"));
            assertEquals(0, run.game.value("asset.harbor__0_flag"));
            assertTrue(run.align(db.rules));
            assertTrue(use(db, run, "sailing start"));
            assertEquals(9, run.game.get(Stat.LEFT));
            mine(run, 9);
            db.store.markDirty(run.anchor(OVERWORLD));
            db.sessions.detachPlayer(id);
            assertSame(db.rules, db.join(db.first, id).game.rules);
        }
    }

    @Test
    void featureCanReferenceCurrencyDeclaredByALaterInstance() {
        var docs = OneBlockExamples.files();
        String path = OneBlockExamples.gamePath("crystal");
        String game = OneBlockExamples.text("packs/default/" + path);
        docs.put(path, com.aether.core.config.YamlLoader.parseString(game
                .replace("  crystal: {kind: currency, name: 水晶, scope: player}\n", "")
                .replace("instances:\n", "instances:\n  z_currency: {use: 'ob:currency', local: crystal, with: {name: 水晶}}\n")));
        var p = OneBlockExamples.rules("crystal_demo", docs);
        var j = new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), p, new OneBlockGame.Account());
        OneBlockPipeline.mine(j, OVERWORLD);
        assertEquals(1, j.value("asset.crystal__crystal"));
    }

    @Test
    void reusableProjectionsRefreshAfterThirdClearAndQueriesNeverSpendDuration() {
        var p = OneBlockExamples.forPreset("crystal_demo");
        var j = new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), p, new OneBlockGame.Account());
        j.set(Stat.RANK, 4);
        j.resetCycle();
        j.write(p.symbols.slot("asset.crystal__crystal"), 360);
        var end = OneBlockGame.Role.END;
        var entry = OneBlockCommands.parse(p, "use crystal crystal_keep 0".split(" "), end);
        for (int i = 0; i < 3; i++) {
            assertTrue(OneBlockDecisions.apply(j, entry));
            assertEquals(0, j.value("asset.crystal__sprint__left"));
            for (int wave = 1; wave <= 2; wave++) {
                var choice = new OneBlockDecisions.Choice(OneBlockDecisions.Action.WAVE, wave, 0, end);
                assertTrue(OneBlockDecisions.apply(j, choice));
                assertFalse(OneBlockDecisions.apply(j, choice));
            }
        }
        for (int i = 0; i < 10; i++) assertEquals(1.15, OneBlockPipeline.speed(j, OVERWORLD), 0.00001);
        assertEquals(20, j.value("asset.crystal__sprint__left"));
        for (int i = 0; i < 20; i++) OneBlockPipeline.mine(j, OVERWORLD);
        assertEquals(0, j.value("asset.crystal__sprint__left"));
        assertEquals(1, OneBlockPipeline.speed(j, OVERWORLD), 0.00001);
    }

    @Test
    void firstActCanBeCountedOnceAndProgressInvalidatesAttributes(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var preset = dir.resolve("packs/harbor/games/coast.yml");
        String initial = Files.readString(preset).replace("acts: 2", "acts: 6, first-act: true");
        var game = dir.resolve(DOCK);
        Files.writeString(game, Files.readString(game).replace("instances:", """
                instances:
                  tracker:
                    use: ob:counter
                    local: starts
                  pace:
                    use: ob:passive
                    with:
                      modifiers:
                        - {channel: stat.progress_step, op: add, value: 3, when: "cycle.progress > 0"}
                      triggers:
                        - on: act-start
                          grants: [{kind: asset, op: add, target: starts, value: 1}]
                """));
        for (var flag : new boolean[]{true, false}) {
            Files.writeString(preset, initial.replace("first-act: true", "first-act: " + flag));
            var j = new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), reload(loader), new OneBlockGame.Account());
            OneBlockPipeline.mine(j, OVERWORLD);
            assertEquals(1, j.get(Stat.PROGRESS));
            j.adopt(reload(loader));
            OneBlockPipeline.mine(j, OVERWORLD);
            assertEquals(5, j.get(Stat.PROGRESS));
            for (int n = 0; n < 12; n++) OneBlockPipeline.mine(j, OVERWORLD);
            assertEquals(flag ? 6 : 5, j.value("asset.pier__starts"));
        }
    }

    @Test
    void inheritedRealmUsesDefaultPoolAndButtonsRespectMinimumQuantity(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var coast = dir.resolve("packs/harbor/games/coast.yml");
        Files.writeString(coast, Files.readString(coast).replace(", phases: [\"harbor:quay\"]", ""));
        var dock = dir.resolve(DOCK);
        Files.writeString(dock, Files.readString(dock).replace("min: 1, max: 16", "min: 2, max: 16")
                .replace("instances:", "instances:\n  send: {use: ob:button, with: {name: Send, entry: store, inputs: 1}}"));
        var next = reload(loader);
        assertEquals(2, next.entries.get("pier.store").min());
        assertArrayEquals(new int[]{0}, next.expeditions.findById("sailing__dive").phases());
    }

    @Test
    void duplicateGameMountsHavePrivateCountersAcrossFileMoves(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var path = dir.resolve(PRESET);
        String original = Files.readString(path);
        String extra = original.substring(original.indexOf("  pier:"), original.indexOf("  sailing:"))
                .replace("  pier:", "  reef:").replace("interval: 4", "interval: 3");
        Files.writeString(path, original.replace("  sailing:", extra + "  sailing:"));
        Path dock = dir.resolve(DOCK);
        Files.writeString(dock, Files.readString(dock).replace("instances:", """
                math:
                  constants: {lower: 1}
                  formulas: {ready: "math.lower <= param.interval"}
                active-when: math.ready
                instances:
                  ship:
                    use: ob:button
                    with: {name: Send, entry: store, inputs: 1}
                """));
        var j = new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), reload(loader), new OneBlockGame.Account());
        var run = new OneBlockRun(j);
        mine(run, 5);
        assertEquals(4, j.value(PEARL));
        assertEquals(1, j.value(REMAINDER));
        assertEquals(2, j.value("asset.reef__digs__remainder"));
        var menu = OneBlockMenus.args(j);
        assertTrue(menu.containsValue("use pier store"));
        assertTrue(menu.containsValue("use reef store"));
        var nested = Files.createDirectories(dir.resolve("packs/harbor/games/season"));
        Files.move(dir.resolve(DOCK), nested.resolve("renamed.yml"));
        assertTrue(run.align(reload(loader)));
        mine(run, 1);
        assertEquals(6, j.value(PEARL));
        assertEquals(2, j.value(REMAINDER));
        assertEquals(0, j.value("asset.reef__digs__remainder"));
    }
}
