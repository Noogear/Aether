package com.aether.sky.addon.oneblock.pack;

import com.aether.sky.addon.oneblock.game.OneBlockDecisions;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockMenus;
import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.runtime.OneBlockCommands;
import com.aether.sky.addon.oneblock.storage.OneBlockLedgerTest;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Role.OVERWORLD;
import static org.junit.jupiter.api.Assertions.*;

final class OneBlockStandaloneTest {
    private static final Path SOURCE = Path.of("src/test/resources/harbor");
    private static final String CONTENT = "packs/harbor/presets/tide.yml";

    private static OneBlockPackLoader install(Path dir) throws Exception {
        copyContent(dir);
        var config = com.aether.core.config.YamlLoader.loadFile(dir.resolve("config.yml"));
        return new OneBlockPackLoader(dir, path -> fail("Bundled resource " + path), null,
                () -> config.string("preset", ""), () -> {});
    }

    private static void copyContent(Path dir) throws Exception {
        for (String file : java.util.List.of("config.yml", "packs/harbor/pack.yml", "packs/harbor/phases/quay.yml",
                "packs/harbor/games/coast.yml", "packs/harbor/games/fishing.yml", "packs/harbor/games/dock.yml", CONTENT)) {
            Files.createDirectories(dir.resolve(file).getParent());
            Files.copy(SOURCE.resolve(file), dir.resolve(file));
        }
    }

    @Test
    void replaceEntireOfficialPackAndPhaseTreeInOneReload(@TempDir Path dir) throws Exception {
        var selection = new java.util.concurrent.atomic.AtomicReference<>("default:full_challenge");
        var loader = new OneBlockPackLoader(dir, path -> getClass().getResourceAsStream("/" + path),
                null, selection::get, () -> {});
        var original = loader.get();
        var run = new OneBlockRun(new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), original, new OneBlockGame.Account()));
        run.game.income(217);
        run.anchor(OVERWORLD).advanceStage();
        Files.move(dir.resolve("packs"), dir.resolve("old-packs"));
        copyContent(dir);
        var prepared = loader.prepareReload();
        selection.set("harbor:tide");
        prepared.commit();
        assertSame(original, loader.get());
        prepared.afterCommit();
        assertTrue(run.align(loader.get()));
        assertFalse(run.game.rules.symbols.assets.containsKey("coins"));
        assertEquals("harbor:quay", run.game.rules.route.phase(run.anchor(OVERWORLD).position()).id());
        run.anchor(OVERWORLD).advanceStage();
        assertEquals(2, run.game.value("asset.harbor__0_pearl"));
        assertNull(OneBlockCommands.parse(run.game.rules, "use gear craft".split(" "), OVERWORLD));
        assertTrue(run.align(original));
        assertEquals(217, run.game.get(OneBlockGame.Stat.COINS));
    }

    @Test
    void blankInstallUsesOnlyUserYamlAndReloadsWithoutBundledContent(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var local = dir.resolve(CONTENT);
        var source = Files.readString(local);
        assertEquals(1, loader.get().phases.phases().size());
        assertEquals(3, loader.get().symbols.assets.size());
        assertTrue(loader.get().expeditions.dungeons.isEmpty());
        try (var db = new OneBlockLedgerTest.Fixture(dir, loader.get())) {
            var run = db.join(db.first, UUID.randomUUID());
            var j = run.game;
            assertEquals("use fishing hook", OneBlockMenus.args(j).get("ob_cmd0"));
            assertFalse(run.anchor(OneBlockGame.Role.NETHER).visible());
            assertFalse(run.anchor(OneBlockGame.Role.END).visible());
            for (int i = 0; i < 2; i++) run.anchor(OVERWORLD).advanceStage();
            assertEquals(4, j.value("asset.harbor__0_pearl"));
            var buy = OneBlockCommands.parse(j.rules, "use fishing hook".split(" "), OVERWORLD);
            assertTrue(db.store.decide(run, buy).join());
            for (int i = 0; i < 4; i++) run.anchor(OVERWORLD).advanceStage();
            assertTrue(j.ready());
            assertEquals("claim", OneBlockMenus.args(j).get("ob_cmd1"));
            assertTrue(db.act(run, OneBlockDecisions.Action.CLAIM, 0, 0));
            assertEquals(2, j.value("asset.harbor__0_ribbon"));
            assertTrue(db.act(run, OneBlockDecisions.Action.REBIRTH, 0, 0));
            assertEquals(15, j.value("asset.harbor__0_pearl"));
            assertEquals(0, j.value("asset.harbor__0_ribbon"));
            assertEquals(1, j.value("upgrade.fishing__hook"));
            Files.writeString(local, source.replace("fishing\", enabled: true", "fishing\", enabled: false"));
            var revision = loader.prepareReload();
            revision.commit();
            revision.afterCommit();
            db.rules = loader.get();
            assertTrue(run.align(db.rules));
            run.anchor(OVERWORLD).advanceStage();
            assertEquals(15, j.value("asset.harbor__0_pearl"));
            Files.writeString(local, source.replace("harbor:fishing", "harbor:unknown"));
            assertThrows(RuntimeException.class, loader::prepareReload);
            assertSame(db.rules, loader.get());
            Files.delete(local);
            assertThrows(RuntimeException.class, loader::prepareReload);
            assertFalse(Files.exists(dir.resolve("packs/default/presets/full_challenge.yml")));
            assertSame(db.rules, loader.get());
            Files.writeString(local, source);
            var resume = loader.prepareReload();
            resume.commit();
            resume.afterCommit();
            db.rules = loader.get();
            assertTrue(run.align(db.rules));
            run.anchor(OVERWORLD).advanceStage();
            assertEquals(17, j.value("asset.harbor__0_pearl"));
        }
    }

    @Test
    void dockMayCloseWithoutRetiringSharedPlayerCurrency(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var preset = dir.resolve(CONTENT);
        Files.writeString(preset, Files.readString(preset).replace("dock\", enabled: true", "dock\", enabled: false")
                .replace("income: 2", "income: 4"));
        var change = loader.prepareReload();
        change.commit();
        change.afterCommit();
        var j = new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), loader.get(), new OneBlockGame.Account());
        OneBlockPipeline.mine(j, OVERWORLD);
        assertEquals(4, j.value("asset.harbor__0_pearl"));
        assertNull(OneBlockCommands.parse(j.rules, "use dock load 1".split(" "), OVERWORLD));
        assertTrue(OneBlockDecisions.apply(j, OneBlockCommands.parse(j.rules, "use fishing hook".split(" "), OVERWORLD)));
    }

    @Test
    void sharedBalanceIsReadAtCommitAndBeforeDeduction(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var dock = dir.resolve("packs/harbor/games/dock.yml");
        String original = Files.readString(dock);
        Files.writeString(dock, original.replace("name: 提货", "name: 提货\n      when: asset.cargo >= 2")
                .replace("value: {ref: param.rate}", "value: asset.cargo + param.rate"));
        var change = loader.prepareReload();
        change.commit();
        change.afterCommit();
        try (var db = new OneBlockLedgerTest.Fixture(dir, loader.get())) {
            var depositor = db.join(db.first, UUID.randomUUID());
            var taker = db.join(db.first, UUID.randomUUID());
            var rules = loader.get();
            var load = OneBlockCommands.parse(rules, "use dock load 1".split(" "), OVERWORLD);
            var unload = OneBlockCommands.parse(rules, "use dock unload 1".split(" "), OVERWORLD);
            for (int n = 0; n < 4; n++) depositor.anchor(OVERWORLD).advanceStage();
            assertTrue(db.store.decide(depositor, load).join());
            assertFalse(db.store.decide(taker, unload).join());
            assertTrue(db.store.decide(depositor, load).join());
            assertTrue(db.store.decide(taker, unload).join());
            assertEquals(6, taker.game.value("asset.harbor__0_pearl"));
            assertFalse(db.store.decide(taker, unload).join());
        }
    }

    @Test
    void islandCargoIsAtomicAcrossPlayersAndIsolatedByIsland(@TempDir Path dir) throws Exception {
        try (var db = new OneBlockLedgerTest.Fixture(dir, install(dir).get())) {
            var first = db.join(db.first, UUID.randomUUID());
            var second = db.join(db.first, UUID.randomUUID());
            var remote = db.join(db.second, UUID.randomUUID());
            var load = OneBlockCommands.parse(first.game.rules, "use dock load 1".split(" "), OVERWORLD);
            var unload = OneBlockCommands.parse(first.game.rules, "use dock unload 1".split(" "), OVERWORLD);
            assertFalse(db.store.decide(first, load).join());
            for (int n = 0; n < 2; n++) first.anchor(OVERWORLD).advanceStage();
            assertTrue(db.store.decide(first, load).join());
            assertEquals(0, first.game.value("asset.harbor__0_pearl"));
            assertFalse(db.store.decide(remote, unload).join());
            var left = db.store.decide(first, unload);
            var right = db.store.decide(second, unload);
            assertNotEquals(left.join(), right.join());
            assertEquals(4, first.game.value("asset.harbor__0_pearl") + second.game.value("asset.harbor__0_pearl"));
            assertFalse(db.store.decide(second, unload).join());
        }
    }

    @Test
    void customEndTrackAllowsRegularMiningAndRankCapIsFinal(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var path = dir.resolve("packs/harbor/games/coast.yml");
        Files.writeString(path, Files.readString(path)
                .replace("ob:overworld", "ob:end").replace("quota: 10", "sealed: false, quota: 10")
                .replace("cap: 100", "cap: 1"));
        var change = loader.prepareReload();
        change.commit();
        change.afterCommit();
        var run = new OneBlockRun(new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), loader.get(), new OneBlockGame.Account()));
        var end = run.anchor(OneBlockGame.Role.END);
        assertTrue(end.visible());
        for (int i = 0; i < 10; i++) end.advanceStage();
        assertTrue(end.visible());
        assertTrue(run.game.ready());
        assertTrue(OneBlockDecisions.apply(run.game, OneBlockCommands.parse(run.game.rules, new String[]{"rebirth"}, OVERWORLD)));
        for (int i = 0; i < 10; i++) end.advanceStage();
        assertFalse(run.game.ready());
        assertEquals(1, run.game.rank());
    }

    @Test
    void acceleratedStepCrossesSupplyPointOnlyOnce(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var dock = dir.resolve("packs/harbor/games/dock.yml");
        Files.writeString(dock, Files.readString(dock).replace("instances:", """
                instances:
                  buoy:
                    use: ob:once
                    with:
                      world: overworld
                      rank: 0
                      range: { min: 3, max: 3 }
                      loot:
                        - { weight: 1, items: [{ material: TORCH, amount: 16 }] }
                """));
        var change = loader.prepareReload();
        change.commit();
        change.afterCommit();
        var j = new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), loader.get(), new OneBlockGame.Account());
        j.write(j.rules.symbols.slot("upgrade.fishing__hook"), 1);
        OneBlockPipeline.mine(j, OVERWORLD);
        assertTrue(j.pendingDrops.isEmpty());
        OneBlockPipeline.mine(j, OVERWORLD);
        assertEquals(org.bukkit.Material.TORCH, j.pendingDrops.getFirst().items().getFirst().material());
        OneBlockPipeline.mine(j, OVERWORLD);
        assertTrue(j.pendingDrops.isEmpty());
    }

    @Test
    void nestedIslandOutputIsAtomicAndDisabledCurrencyNeverBurnsTheInput(@TempDir Path dir) throws Exception {
        var loader = install(dir);
        var dock = dir.resolve("packs/harbor/games/dock.yml");
        var original = Files.readString(dock);
        var nested = original.replace("""
                        - kind: asset
                          target: cargo
                          op: add
                          value: 1
                """, """
                        - kind: split
                          chance: 1
                          pass: {kind: asset, target: cargo, op: add, value: 1}
                          fail: {kind: asset, target: pearl, op: add, value: 1}
                """);
        assertNotEquals(original, nested);
        Files.writeString(dock, nested);
        var change = loader.prepareReload();
        change.commit();
        change.afterCommit();
        try (var db = new OneBlockLedgerTest.Fixture(dir, loader.get())) {
            var run = db.join(db.first, UUID.randomUUID());
            var load = OneBlockCommands.parse(db.rules, "use dock load 1".split(" "), OVERWORLD);
            var take = OneBlockCommands.parse(db.rules, "use dock unload 1".split(" "), OVERWORLD);
            for (int n = 0; n < 2; n++) run.anchor(OVERWORLD).advanceStage();
            assertTrue(db.store.decide(run, load).join());
            assertTrue(db.store.decide(run, take).join());
            assertFalse(db.store.decide(run, take).join());
            Files.writeString(dock, nested.replace("local: cargo", "local: cargo\n    enabled: false"));
            var disable = loader.prepareReload();
            disable.commit();
            disable.afterCommit();
            db.rules = loader.get();
            assertTrue(run.align(db.rules));
            assertFalse(db.store.decide(run, load).join());
            assertEquals(4, run.game.value("asset.harbor__0_pearl"));
        }
    }
}
