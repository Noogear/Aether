package com.aether.sky.addon.oneblock.pack;

import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockActions;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.runtime.OneBlockCommands;
import com.aether.sky.addon.oneblock.storage.OneBlockLedgerTest;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Role.OVERWORLD;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;
import static org.junit.jupiter.api.Assertions.*;

final class OneBlockIndependenceTest {
    private static final String FULL = "presets/crystal_demo.yml";
    private static final Map<String, YamlSection> FILES = OneBlockExamples.files();
    private static final YamlSection ROOT = FILES.get(FULL);
    private static final List<String> IDS = List.copyOf(ROOT.section("mounts").keys());

    private static OneBlockPack load(YamlSection root, String omit, boolean minimal) {
        var catalog = new OneBlockCatalog();
        catalog.add("default", "pack", YamlLoader.parseString(OneBlockExamples.text("packs/default/pack.yml")));
        FILES.forEach((file, value) -> {
            if (file.startsWith("presets/") || !omit.isEmpty() && file.startsWith("games/") && file.endsWith("/" + omit + ".yml")) return;
            if (minimal && file.startsWith("games/") && !root.section("mounts").keys().stream()
                    .anyMatch(id -> root.string("mounts." + id + ".use", "").equals("default:" + value.string("id", "")))) return;
            if (file.startsWith("lang/")) catalog.language("default", file.substring(5), value);
            else catalog.add("default", file.substring(0, file.indexOf('/')), value);
        });
        catalog.add("default", "presets", root);
        String id = "default:" + root.string("id", "");
        return new OneBlockPack(id, OneBlockExamples.PHASES, catalog.assemble(id));
    }

    private static OneBlockRun run(OneBlockPack plan) {
        var game = new OneBlockGame(new UUID(1, 2), new UUID(3, 4), plan, new OneBlockGame.Account());
        var run = new OneBlockRun(game);
        run.anchor(OVERWORLD).advanceStage();
        return run;
    }

    private static YamlSection minimal(Map<String, ?> rows) {
        return YamlSection.EMPTY.withEntries(Map.of("id", "solo", "mounts", rows));
    }

    private static boolean act(OneBlockGame j, String input) {
        var c = OneBlockCommands.parse(j.rules, input.split(" "), OVERWORLD);
        return c != null && OneBlockDecisions.apply(j, c);
    }

    @Test
    void deleteFileUnmountSoloAndRepeatEveryTemplate() {
        assertEquals(38, IDS.size());
        List<String> failures = new ArrayList<>();
        for (String id : IDS) {
            var mounts = new LinkedHashMap<>(ROOT.section("mounts").rawMap());
            var row = mounts.remove(id);
            var reduced = ROOT.withValue("mounts", Map.copyOf(mounts));
            var one = minimal(Map.of("only", Map.of("use", "default:" + id)));
            var twice = minimal(Map.of("left", Map.of("use", "default:" + id), "right", Map.of("use", "default:" + id)));
            mounts.put(id, row);
            mounts.put("copy", row);
            var duplicate = ROOT.withValue("mounts", mounts);
            for (var root : List.of(ROOT, reduced, one, twice, duplicate)) {
                try {
                    var plan = load(root, root == ROOT ? id : "", root == one || root == twice);
                    var installed = new java.util.TreeSet<String>();
                    for (var board : plan.boards.values()) {
                        installed.addAll(board.mounts);
                        assertEquals(1, run(board).game.get(LIFETIME));
                    }
                    if (root == one) assertTrue(installed.contains("only"), id);
                    if (root == twice) assertTrue(installed.containsAll(List.of("left", "right")), id);
                    if (root == duplicate) assertTrue(installed.containsAll(List.of(id, "copy")), id);
                    if (root == ROOT || root == reduced) assertFalse(installed.contains(id), id);
                } catch (RuntimeException failure) {
                    failures.add(id + "/" + (root == one ? "solo" : root == twice ? "twice" :
                            root == duplicate ? "duplicate" : root == reduced ? "unmount" : "delete") + " " + failure);
                }
            }
        }
        assertEquals(List.of(), failures);
    }

    @Test
    void independentSwitchesAndRuntimeConditionsCompileForEveryOfficialMount() {
        for (String id : IDS) {
            var paused = ROOT.withValue("mounts." + id + ".enabled", false);
            var plan = assertDoesNotThrow(() -> load(paused, "", false), id);
            assertFalse(plan.mounts.contains(id), id);
            assertEquals(37, plan.mounts.size(), id);
            assertEquals(1, run(plan).game.get(LIFETIME));
            var condition = ROOT.withValue("mounts." + id + ".active-when", "0");
            assertDoesNotThrow(() -> run(load(condition, "", false)), id);
        }
    }

    @Test
    void twoPrivateChoicesAndMiningCurrenciesSurviveRemovalAndReordering() {
        var root = YamlLoader.parseString("""
                id: private_demo
                mounts:
                  aa: {use: 'default:boon', with: {unlock_rank: 0}}
                  bb: {use: 'default:boon', with: {unlock_rank: 0}}
                  red: {use: 'default:crystal', with: {yield_each: 5}}
                  blue: {use: 'default:crystal', with: {yield_each: 2}}
                """);
        var game = run(load(root, "", true)).game;
        assertTrue(act(game, "use bb force 1"));
        assertEquals(1, game.value("asset.bb__blessing"));
        assertEquals(0, game.value("asset.aa__blessing"));
        assertEquals(1, game.value("state.bb__force"));
        assertEquals(0, game.value("state.aa__force"));
        assertEquals(5, game.value("asset.red__crystal"));
        assertEquals(2, game.value("asset.blue__crystal"));
        assertTrue(act(game, "use red prism"));
        assertEquals(0, game.value("asset.red__crystal"));
        assertEquals(0, game.value("upgrade.blue__prism"));
        assertFalse(act(game, "use blue prism"));
        var mounts = new LinkedHashMap<>(root.section("mounts").rawMap());
        mounts.remove("bb");
        mounts.remove("red");
        game.adopt(load(root.withValue("mounts", mounts), "", true));
        assertTrue(act(game, "use aa fortune 1"));
        OneBlockPipeline.mine(game, OVERWORLD);
        game.adopt(load(root, "", true));
        assertEquals(1, game.value("state.bb__force"));
        assertEquals(1, game.value("state.aa__fortune"));
        assertEquals(1, game.value("upgrade.red__prism"));
        assertEquals(4, game.value("asset.blue__crystal"));
    }

    @Test
    void starRunsOutsideCycle() {
        var live = run(load(minimal(Map.of("lone", Map.of("use", "default:star"))), "", true)).anchor(OVERWORLD);
        assertTrue(live.run.game.vanilla());
        for (int i = 1; i < 400; i++) live.advanceStage();
        assertEquals(400, live.run.game.get(LIFETIME));
        assertTrue(live.run.game.value("event.lone__star") > 0);
    }

    @Test
    void everyPairAndEverySubsetOfTheEquipmentLoopIsPlayable() {
        int pairs = 0;
        for (int i = 0; i < IDS.size(); i++) {
            for (int k = i + 1; k < IDS.size(); k++) {
                combination(List.of(IDS.get(i), IDS.get(k)));
                pairs++;
            }
        }
        assertEquals(703, pairs);
        var loop = List.of("gear", "dungeons", "collections", "portal", "realms");
        for (int mask = 0; mask < 32; mask++) {
            var selected = new ArrayList<>(IDS);
            for (int n = 0; n < loop.size(); n++) if ((mask & (1 << n)) == 0) selected.remove(loop.get(n));
            combination(selected);
        }
    }

    private static void combination(List<String> ids) {
        var mounts = new LinkedHashMap<>(ROOT.section("mounts").rawMap());
        mounts.keySet().retainAll(ids);
        var pack = assertDoesNotThrow(() -> load(ROOT.withValue("mounts", mounts), "", true), ids::toString);
        assertTrue(pack.mounts.containsAll(ids));
        var j = run(pack).game;
        if (!pack.tracks.enabled) return;
        int count = 0;
        while (!j.ready() && count++ < 2000) OneBlockPipeline.mine(j, OVERWORLD);
        assertTrue(j.ready(), ids::toString);
        assertTrue(act(j, "rebirth 1"), ids::toString);
        assertEquals(1, j.rank());
    }

    @Test
    void typedTargetOnlyChangesTheLinkedGaugeAndMissingPortsFailClosed() {
        var root = YamlLoader.parseString("""
                id: buffs
                mounts:
                  talent: {use: 'default:talent', inputs: {rush: '?amber.rush'}}
                  amber: {use: 'default:fever', with: {duration: 25}}
                  azure: {use: 'default:fever', with: {duration: 60}}
                """);
        var j = run(load(root, "", true)).game;
        j.set(RANK, 1);
        j.resetCycle();
        j.write(j.rules.symbols.slot("upgrade.talent__talent"), 5);
        j.set(LIFETIME, 199);
        OneBlockPipeline.mine(j, OVERWORLD);
        assertEquals(35, j.value("state.amber__fever"));
        assertEquals(60, j.value("state.azure__fever"));
        var invalid = root.withValue("mounts.talent.inputs.rush", "?amber.missing");
        assertThrows(IllegalArgumentException.class, () -> load(invalid, "", true));
        var mounts = new LinkedHashMap<>(root.section("mounts").rawMap());
        mounts.remove("amber");
        j.adopt(load(root.withValue("mounts", mounts), "", true));
        j.set(LIFETIME, 399);
        OneBlockPipeline.mine(j, OVERWORLD);
        assertEquals(60, j.value("state.azure__fever"));
    }

    @Test
    void twoMarketsSeparateOrdersAndBalancesAcrossReconnect(@TempDir Path dir) {
        var root = minimal(Map.of("north", Map.of("use", "default:market"),
                "south", Map.of("use", "default:market")));
        var pack = load(root, "", true);
        try (var db = new OneBlockLedgerTest.Fixture(dir, pack)) {
            var owner = UUID.randomUUID();
            var client = UUID.randomUUID();
            var first = db.join(db.first, owner);
            var buyer = db.join(db.first, client);
            for (int i = 0; i < 320; i++) {
                OneBlockPipeline.mine(first.game, OVERWORLD);
                OneBlockPipeline.mine(buyer.game, OVERWORLD);
            }
            assertTrue(db.act(first, OneBlockDecisions.Action.CLAIM, 0, 0));
            assertTrue(db.act(buyer, OneBlockDecisions.Action.CLAIM, 0, 0));
            assertTrue(db.act(first, OneBlockDecisions.Action.SELL, 3, 400));
            long lot = db.store.listings(0, owner).join().getFirst().id();
            assertTrue(db.store.select(client, "south"));
            var other = db.store.acquire(db.first, client);
            assertNotSame(buyer, other);
            assertEquals(0, other.game.get(COINS));
            assertTrue(db.store.listings(0, client).join().isEmpty());
            other.game.set(COINS, 400);
            assertFalse(db.act(other, OneBlockDecisions.Action.BUY, 400, lot));
            assertEquals(400, other.game.get(COINS));
            assertTrue(db.store.select(client, "north"));
            assertEquals(1200, buyer.game.get(COINS));
            assertTrue(db.act(buyer, OneBlockDecisions.Action.BUY, 400, lot));
            assertTrue(db.act(first, OneBlockDecisions.Action.COLLECT, 0, 0));
            db.sessions.detachPlayer(client);
            assertEquals(800, db.join(db.first, client).game.get(COINS));
            assertEquals(1600, first.game.get(COINS));
        }
    }

    @Test
    void removedMarketReturnsOrdersToOriginalKeysEvenWhenTheWalletIsGone(@TempDir Path dir) {
        var original = load(minimal(Map.of("shop", Map.of("use", "default:market", "board", "main"))), "", true);
        try (var db = new OneBlockLedgerTest.Fixture(dir, original)) {
            var owner = UUID.randomUUID();
            var seller = db.join(db.first, owner);
            var buyer = db.join(db.second, UUID.randomUUID());
            for (int i = 0; i < 640; i++) {
                OneBlockPipeline.mine(seller.game, OVERWORLD);
                OneBlockPipeline.mine(buyer.game, OVERWORLD);
            }
            assertTrue(db.act(seller, OneBlockDecisions.Action.CLAIM, 0, 0));
            assertTrue(db.act(buyer, OneBlockDecisions.Action.CLAIM, 0, 0));
            assertTrue(db.act(seller, OneBlockDecisions.Action.SELL, 3, 200));
            assertTrue(db.act(seller, OneBlockDecisions.Action.SELL, 3, 200));
            var lots = db.store.listings(0, owner).join();
            assertTrue(db.act(buyer, OneBlockDecisions.Action.BUY, 200, lots.getFirst().id()));
            db.rules = load(minimal(Map.of()), "", true);
            assertSame(seller, db.store.acquire(db.first, owner));
            assertTrue(seller.game.rules.symbols.assets.isEmpty());
            assertTrue(db.act(seller, OneBlockDecisions.Action.CANCEL, 0, lots.getLast().id()));
            assertTrue(db.act(seller, OneBlockDecisions.Action.COLLECT, 0, 0));
            assertFalse(db.act(seller, OneBlockDecisions.Action.COLLECT, 0, 0));
            db.sessions.detachPlayer(owner);
            db.rules = original;
            var restored = db.join(db.first, owner).game;
            assertEquals(1, restored.value("asset.shop__ticket"));
            assertEquals(2600, restored.get(COINS));
        }
    }

    @Test
    void workshopHasNoPhantomBoardAfterPhysicalDeletionAndManyDuplicateMountsCoexist() {
        var workshop = load(FILES.get("presets/workshop.yml"), "gear", false);
        assertEquals(37, workshop.boards.size());
        assertFalse(workshop.boards.containsKey("gear"));
        assertTrue(workshop.missing.contains("gear"));
        var all = new LinkedHashMap<>(ROOT.section("mounts").rawMap());
        ROOT.section("mounts").rawMap().forEach((id, row) -> all.put("copy_" + id, row));
        var pack = load(ROOT.withValue("mounts", all), "", false);
        var names = new java.util.TreeSet<String>();
        for (var board : pack.boards.values()) {
            names.addAll(board.mounts);
            assertEquals(1, run(board).game.get(LIFETIME));
        }
        assertEquals(all.keySet(), names);
    }

    private static OneBlockRun trained(OneBlockPack plan, int rank) {
        var run = run(plan);
        var j = run.game;
        while (j.rank() < rank) {
            int guard = 0;
            while (!j.ready() && guard++ < 100000) {
                var role = j.get(OW) >= j.overworld() && j.get(NE) < j.nether() ? OneBlockGame.Role.NETHER : OVERWORLD;
                OneBlockPipeline.mine(j, role);
            }
            assertTrue(act(j, "rebirth 1"), () -> plan.board + " R" + j.rank());
        }
        return run;
    }

    @Test
    void everyWorkshopSpaceRunsFromAColdStart() {
        var pack = OneBlockExamples.forPreset("workshop");
        assertEquals(38, pack.boards.size());
        for (String id : IDS) {
            var plan = pack.requireBoard(id);
            assertEquals(java.util.Set.of(id), plan.mounts);
            var j = trained(plan, plan.tracks.enabled ? 1 : 0).game;
            assertTrue(j.get(LIFETIME) > 0, id);
        }
        var effects = run(pack.requireBoard("effects")).game;
        for (int i = 1; i < 20; i++) OneBlockPipeline.mine(effects, OVERWORLD);
        assertEquals("default:chime", effects.notice);
        var pity = run(pack.requireBoard("pity")).game;
        for (int i = 1; i < 220; i++) OneBlockPipeline.mine(pity, OVERWORLD);
        assertTrue(pity.value("event.pity__sample.hits") >= 1);
    }

    @Test
    void soloAugmentsAndAssistanceHavePlayableLocalTargets() {
        var pack = OneBlockExamples.forPreset("workshop");
        for (String id : List.of("juice", "catalyst", "assist")) {
            boolean assist = id.equals("assist");
            var run = trained(pack.requireBoard(id), assist ? 1 : 7);
            var j = run.game;
            long tickets = j.value("asset." + id + "__pass");
            assertTrue(act(j, "use " + id + " trial " + (assist ? 0 : 1)), id);
            assertEquals(tickets - 1, j.value("asset." + id + "__pass"));
            if (id.equals("juice")) {
                assertEquals(1, j.get(JUICED));
                for (int i = 0; i < 16; i++) OneBlockPipeline.mine(j, OVERWORLD);
            } else {
                if (assist) assertTrue(run.admit(UUID.randomUUID()));
                else assertEquals(1, j.get(CATALYST));
                assertTrue(OneBlockDecisions.apply(j, new OneBlockDecisions.Choice(OneBlockDecisions.Action.WAVE, 1, 0, OVERWORLD)));
            }
            assertNull(j.expedition);
            assertTrue(j.get(PROGRESS) >= (assist ? 8 : 32), id);
        }
    }

    @Test
    void duetUsesTwoPrivateMiningBalancesAndOneExplicitPaymentAccount() {
        var pack = OneBlockExamples.forPreset("duet");
        var j = trained(pack, 2).game;
        assertEquals(120000, j.get(COINS));
        assertTrue(act(j, "use short buy 1"));
        assertTrue(act(j, "use long buy 1"));
        assertEquals(118200, j.get(COINS));
        assertEquals(60, j.value("state.short__tonic"));
        assertEquals(300, j.value("state.long__tonic"));
        var first = run(pack).game;
        assertEquals(5, first.value("asset.red__crystal"));
        var balances = OneBlockActions.catalog(first).getFirst();
        assertTrue(balances.contains("[red] 水晶 × 5"));
        assertTrue(balances.contains("[blue] 水晶 × 2"));
        assertEquals(0, j.value("asset.environment__souls"));
        assertEquals(2, first.value("asset.blue__crystal"));
        assertTrue(act(first, "use red prism"));
        assertEquals(0, first.value("asset.red__crystal"));
        assertEquals(2, first.value("asset.blue__crystal"));
    }

    @Test
    void liveRemovalReloadAndColdStartNeverReinstallDeletedOfficialGames(@TempDir Path dir) throws Exception {
        var preset = new java.util.concurrent.atomic.AtomicReference<>("default:workshop");
        var loader = new OneBlockPackLoader(dir, n -> getClass().getResourceAsStream("/" + n), null, preset::get, () -> {});
        var games = dir.resolve("packs/default/games");
        var crystal = dir.resolve("packs/default/" + OneBlockExamples.gamePath("crystal"));
        var removed = dir.resolve("saved.yml");
        java.nio.file.Files.move(crystal, removed);
        var update = loader.prepareReload();
        update.commit();
        assertEquals(38, loader.get().boards.size());
        update.afterCommit();
        assertEquals(37, loader.get().boards.size());
        assertFalse(loader.get().boards.containsKey("crystal"));
        var stable = loader.get();
        java.nio.file.Files.writeString(crystal, "id: crystal\ninstances: {bad: {use: 'ob:unknown'}}\n");
        assertThrows(IllegalArgumentException.class, loader::prepareReload);
        assertSame(stable, loader.get());
        java.nio.file.Files.move(removed, crystal, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        preset.set("default:duet");
        update = loader.prepareReload();
        update.commit();
        update.afterCommit();
        assertEquals(5, run(loader.get()).game.value("asset.red__crystal"));
        java.nio.file.Files.move(games, dir.resolve("outside"));
        var cold = new OneBlockPackLoader(dir, n -> getClass().getResourceAsStream("/" + n), null, preset::get, () -> {});
        assertFalse(java.nio.file.Files.exists(games));
        assertTrue(cold.get().mounts.isEmpty());
        assertTrue(run(cold.get()).game.vanilla());
    }

    @Test
    void sharedCrystalAccountIsOptInAndDoesNotAliasAMountNamedAfterItsPack() {
        var preset = YamlLoader.parseString("""
                id: sharing
                mounts:
                  default: {use: "default:crystal", with: {yield_each: 1}}
                  red: {use: "default:crystal", with: {yield_each: 2}, assets: {crystal: "default:relics"}}
                  blue: {use: "default:crystal", with: {yield_each: 3}}
                bindings:
                  blue:
                    assets: {crystal: "default:relics"}
                """);
        var j = run(load(preset, "", true)).game;
        assertEquals(5, j.value("asset.default__0_relics"));
        assertEquals(0, j.value("asset.default__relics"));
        assertEquals(1, j.value("asset.default__crystal"));
        assertTrue(act(j, "use red prism"));
        assertFalse(act(j, "use blue prism"));
        assertEquals(0, j.value("asset.default__0_relics"));
        assertEquals(1, j.value("upgrade.red__prism"));
        assertEquals(0, j.value("upgrade.blue__prism"));
        assertFalse(act(j, "use default prism"));
        var bad = preset.withValue("mounts.red.assets.crystal", "default:extra_pay");
        assertThrows(IllegalArgumentException.class, () -> load(bad, "", true));
    }

    @Test
    void boardContractPinsOnlyThePaidChallengeAndSurvivesOfflineRemoval(@TempDir Path dir) {
        var loader = new OneBlockPackLoader(dir, n -> getClass().getResourceAsStream("/" + n), null, () -> "default:workshop", () -> {});
        var root = loader.get();
        var id = UUID.randomUUID();
        try (var db = new OneBlockLedgerTest.Fixture(dir, root)) {
            db.join(db.first, id);
            assertTrue(db.store.select(id, "juice"));
            var run = db.store.acquire(db.first, id);
            for (int i = 0; i < 320; i++) OneBlockPipeline.mine(run.game, OVERWORLD);
            assertTrue(db.act(run, OneBlockDecisions.Action.CLAIM, 0, 0));
            var enter = OneBlockCommands.parse(run.game.rules, "use juice trial 0".split(" "), OVERWORLD);
            assertTrue(db.store.decide(run, enter).join());
            assertFalse(db.store.select(id, "star"));
            db.sessions.detachPlayer(id);
            db.rules = OneBlockExamples.VANILLA;
            db.join(db.first, id);
            db.rules = root;
            assertTrue(db.store.select(id, "juice"));
            var restored = db.store.acquire(db.first, id);
            assertEquals("juice", restored.game.rules.board);
            assertArrayEquals(run.game.rules.contract, restored.game.rules.contract);
            assertNotNull(restored.game.expedition);
            for (int i = 0; i < 16; i++) OneBlockPipeline.mine(restored.game, OVERWORLD);
            assertNull(restored.game.expedition);
            assertEquals(344, restored.game.get(PROGRESS));
            assertTrue(db.store.select(id, "star"));
            assertEquals(0, db.store.acquire(db.first, id).game.get(LIFETIME));
        }
    }
}
