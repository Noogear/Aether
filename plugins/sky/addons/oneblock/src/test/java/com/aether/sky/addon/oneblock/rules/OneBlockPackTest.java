package com.aether.sky.addon.oneblock.rules;

import com.aether.core.config.YamlLoader;
import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockActions;
import com.aether.sky.addon.oneblock.game.OneBlockCommand;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Action;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions.Choice;
import com.aether.sky.addon.oneblock.game.OneBlockDecisions;
import com.aether.sky.addon.oneblock.game.OneBlockGame.Role;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockMenus;
import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.pack.OneBlockPackLoader;
import com.aether.sky.addon.oneblock.runtime.OneBlockCommands;
import com.aether.sky.addon.oneblock.storage.OneBlockLedgerTest;
import com.aether.sky.addon.oneblock.storage.OneBlockRun;
import org.bukkit.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static com.aether.sky.addon.oneblock.game.OneBlockGame.Role.*;
import static com.aether.sky.addon.oneblock.game.OneBlockGame.Stat.*;
import static org.junit.jupiter.api.Assertions.*;

final class OneBlockPackTest {
    @Test
    void waveFamiliesAndPublicCommandsRespectTheirBoundaries() {
        for (var type : List.of(EntityType.HUSK, EntityType.BOGGED, EntityType.PIGLIN_BRUTE, EntityType.CAVE_SPIDER)) {
            var node = YamlLoader.parseString("entity: " + type.name()).node("entity");
            assertEquals(type, OneBlockExpeditions.WAVE_ENEMY.decodeOrThrow(node));
        }
        for (var type : List.of("player", "boat", "cow", "creeper", "wither", "ender_dragon")) {
            var node = YamlLoader.parseString("entity: " + type).node("entity");
            assertThrows(IllegalArgumentException.class, () -> OneBlockExpeditions.WAVE_ENEMY.decodeOrThrow(node));
        }
        assertNull(OneBlockCommand.find("paid"));
        assertNull(OneBlockCommand.find("wave"));
        assertNull(OneBlockCommand.choice(CRYSTAL.entries, new String[]{"sell", "1"}, OVERWORLD));
        assertNotNull(OneBlockCommand.choice(CRYSTAL.entries, new String[]{"sell", "1", "2"}, OVERWORLD));
    }

    private static final OneBlockPack CRYSTAL = OneBlockExamples.forPreset("crystal_demo");

    private static OneBlockGame game(OneBlockPack rules) {
        return new OneBlockGame(new UUID(10, 5), new UUID(20, 5), rules, new OneBlockGame.Account());
    }

    private static int slot(OneBlockGame j, String key) {
        assertTrue(j.rules.symbols.slots.containsKey(key), key);
        return j.rules.symbols.slots.getInt(key);
    }

    private static Choice request(Role role, String command) {
        var c = OneBlockCommands.parse(CRYSTAL, ("use " + command).split(" "), role);
        assertNotNull(c);
        return c;
    }

    private static void mine(OneBlockGame j, int count) {
        for (int i = 0; i < count; i++) OneBlockPipeline.mine(j, OVERWORLD);
    }

    @Test
    void realCommandsBillBeforeEffectsAndUseFreshBalances() {
        var j = game(CRYSTAL);
        int money = slot(j, "asset.crystal__crystal");
        var upgrade = request(OVERWORLD, "crystal prism");
        assertFalse(OneBlockDecisions.apply(game(OneBlockExamples.FULL), upgrade));
        assertFalse(OneBlockDecisions.apply(game(OneBlockExamples.LOOP), request(OVERWORLD, "core raise")));
        assertFalse(OneBlockDecisions.apply(game(OneBlockExamples.LOOP), request(OVERWORLD, "overclock set 1 10")));
        assertNull(OneBlockCommands.parse(CRYSTAL, "use crystal polish -1 0".split(" "), OVERWORLD));
        assertNull(OneBlockCommands.parse(CRYSTAL, "use crystal prism 1".split(" "), OVERWORLD));
        assertNull(OneBlockCommands.parse(CRYSTAL, "act upgrade ../coins".split(" "), OVERWORLD));
        assertFalse(OneBlockDecisions.apply(j, upgrade));
        mine(j, 10);
        assertEquals(10, j.read(money));
        assertTrue(OneBlockActions.quote(j, upgrade).contains("水晶 × 5"));
        assertTrue(OneBlockDecisions.apply(j, upgrade));
        assertTrue(OneBlockActions.quote(j, upgrade).contains("水晶 × 10"));
        assertEquals(1, j.read(slot(j, "upgrade.crystal__prism")));
        assertEquals(1.1, j.stats().weight(j.rules.mechanics.tags.register("tag.ore")), 0.00001);
        assertTrue(OneBlockDecisions.apply(j, request(OVERWORLD, "crystal polish 2 4")));
        mine(j, 1);
        assertEquals(2, j.read(money));
        assertEquals(1.5, j.stats().value(OneBlockEffects.Channel.PROGRESS_STEP, 1));
        mine(j, 1);
        assertEquals(3, j.read(money));
        assertEquals(0, j.read(slot(j, "state.crystal__polish")));
        assertEquals(1, j.stats().value(OneBlockEffects.Channel.PROGRESS_STEP, 1));
        mine(j, 5);
        assertEquals(3, j.read(slot(j, "state.crystal__flash")));
        assertTrue(OneBlockDecisions.apply(j, request(OVERWORLD, "crystal crystal_boost 1")));
        assertFalse(OneBlockDecisions.apply(j, request(OVERWORLD, "crystal crystal_boost 1")));
        assertTrue(OneBlockPipeline.speed(j, OVERWORLD) > 1);
        mine(j, 23);
        assertEquals(0, j.read(slot(j, "state.crystal__crystal_boost")));
        assertTrue(j.read(slot(j, "event.crystal__geode.pool")) >= 1);
        assertTrue(OneBlockDecisions.apply(j, request(OVERWORLD, "crystal geode")));
        assertTrue(OneBlockActions.catalog(j).stream().anyMatch(row -> row.contains("prism")));
        assertEquals("1", OneBlockMenus.args(j).get("upgrade.crystal__prism"));
        assertEquals("棱镜", OneBlockMenus.args(j).get("name.upgrade.crystal__prism"));
    }

    @Test
    void cachedEffectsInvalidateAtRankModeAndUpgradeChanges() {
        var j = game(CRYSTAL);
        j.set(RANK, 9);
        j.resetCycle();
        assertTrue(OneBlockDecisions.apply(j, request(OVERWORLD, "heat set 2")));
        assertEquals(128, j.stats().value(OneBlockEffects.Channel.REBIRTH_SOULS, 100), 1e-6);
        var run = new OneBlockRun(j);
        var live = run.anchor(OVERWORLD);
        var phase = j.rules.route.phase(j.rules.route.ids(new String[]{"default:mineshaft"})[0]);
        assertEquals(-1, live.weights.pick(j, phase, 123, c -> true));
        j.write(slot(j, "asset.crystal__crystal"), 20);
        assertTrue(OneBlockDecisions.apply(j, request(OVERWORLD, "crystal prism")));
        j.stats();
        assertTrue(live.weights.pick(j, phase, 123, c -> true) >= 0);
        j.write(slot(j, "upgrade.crystal__prism"), 0);
        j.stats();
        assertEquals(-1, live.weights.pick(j, phase, 123, c -> true));
        j.resetCycle();
        assertEquals(100, j.stats().value(OneBlockEffects.Channel.REBIRTH_SOULS, 100));
        assertTrue(OneBlockDecisions.apply(j, request(OVERWORLD, "crystal polish 1 10")));
        assertTrue(run.align(OneBlockExamples.FULL));
        assertFalse(j.rules.symbols.slots.containsKey("state.crystal__polish.budget"));
        assertFalse(OneBlockDecisions.apply(j, request(OVERWORLD, "crystal polish 1 10")));
        assertTrue(run.align(CRYSTAL));
        assertEquals(0, j.read(slot(j, "state.crystal__polish.budget")));
        assertEquals(15, j.read(slot(j, "asset.crystal__crystal")));
    }

    @Test
    void paidNamedChallengesPersistAndSettleExactlyOnce() {
        var j = game(CRYSTAL);
        j.set(RANK, 5);
        j.resetCycle();
        int money = slot(j, "asset.crystal__crystal");
        j.write(money, 12);
        var realm = request(OVERWORLD, "crystal crystal_mine 1");
        assertFalse(OneBlockDecisions.apply(j, realm));
        assertEquals(12, j.read(money));
        j.write(money, 500);
        assertTrue(OneBlockDecisions.apply(j, realm));
        assertEquals(486, j.read(money));
        var run = new OneBlockRun(j);
        assertEquals("default:mineshaft", j.rules.route.phase(run.anchor(OVERWORLD).position()).id());
        assertFalse(run.align(OneBlockExamples.FULL));
        assertSame(CRYSTAL, j.rules);
        mine(j, 24);
        assertEquals(1, j.get(CLEARS));
        assertTrue(j.get(COINS) >= 800);
        assertNull(j.expedition);
        assertTrue(OneBlockDecisions.apply(j, request(END, "crystal crystal_keep 1")));
        assertEquals(2, j.waves());
        assertTrue(OneBlockDecisions.apply(j, new Choice(Action.WAVE, 1, 0, END)));
        var restored = game(CRYSTAL);
        OneBlockGame.restore(restored.account, j.playerBytes());
        restored.restoreRun(j.runBytes());
        assertEquals(2, restored.waves());
        var win = new Choice(Action.WAVE, 2, 0, END);
        long before = restored.value("asset.default__0_relics");
        assertTrue(OneBlockDecisions.apply(restored, win));
        assertFalse(OneBlockDecisions.apply(restored, win));
        assertEquals(before + 3, restored.value("asset.default__0_relics"));
        assertEquals(2, restored.get(CLEARS));
        assertNull(restored.expedition);
    }

    @Test
    void newProfilesMoveAcrossFoldersAndBadReloadRetainsSnapshot(@TempDir Path dir) throws Exception {
        var selected = new java.util.concurrent.atomic.AtomicReference<>("default:full_challenge");
        var loader = new OneBlockPackLoader(dir, n -> getClass().getResourceAsStream("/" + n), null, selected::get, () -> {});
        var pack = dir.resolve("packs/default/games");
        var nested = Files.createDirectories(pack.resolve("custom/server"));
        Files.move(dir.resolve("packs/default/" + OneBlockExamples.gamePath("progression")), nested.resolve("track.yml"));
        Path local = nested.resolve("new.yml");
        var presets = dir.resolve("packs/default/presets");
        var template = Files.readString(presets.resolve("crystal_demo.yml"));
        Files.writeString(presets.resolve("local.yml"), template.replace("id: crystal_demo", "id: local")
                .replace("mounts:\n", "mounts:\n  extension: {use: 'default:extra', inputs: {bonus: crystal.bank}, assets: {coins: 'default:coins'}}\n"));
        Path track = nested.resolve("track.yml");
        Files.writeString(track, Files.readString(track).replace("linear: 4850", "linear: 100"));
        var crystal = dir.resolve("packs/default/" + OneBlockExamples.gamePath("crystal"));
        Files.writeString(crystal, Files.readString(crystal).replace("local: crystal_boost", "local: crystal_boost\n    enabled: false"));
        Files.writeString(local, """
                id: extra
                inputs: {bonus: asset}
                resources: {coins: {scope: player, name: Gold}}
                instances:
                  live:
                    use: ob:passive
                    local: live
                    debug: true
                    with:
                      triggers:
                        - on: after-mine
                          when: cycle.lifetime_breaks >= 1
                          grants:
                            - kind: asset
                              target: input.bonus
                              op: add
                              value: 2
                  spark:
                    use: ob:random
                    local: spark
                    debug: true
                    with:
                      when: cycle.lifetime_breaks == 1
                      chance: 1.0
                      particle:
                        type: dust
                        count: 10
                        data:
                          color: '#ffaa00'
                          size: 1.2
                      sound:
                        type: minecraft:entity.experience_orb.pickup
                        source: player
                        pitch:
                          min: 0.9
                          max: 1.1
                      grants:
                        - kind: asset
                          target: coins
                          op: add
                          value: 1
                """);
        var prepared = loader.prepareReload();
        selected.set("default:local");
        prepared.commit();
        prepared.afterCommit();
        assertFalse(Files.exists(pack.resolve("progression.yml")));
        var current = loader.get();
        assertEquals(8440, current.tracks.goal(2));
        assertFalse(current.mechanics.modifiers.containsKey("crystal__crystal_boost"));
        var j = game(current);
        mine(j, 1);
        assertNotNull(j.noticeFx);
        assertNotNull(j.noticeFx.particle());
        assertNotNull(j.noticeFx.sound());
        assertInstanceOf(org.bukkit.Particle.DustOptions.class, j.noticeFx.particle().spec().data());
        mine(j, 1);
        assertEquals(6, j.read(slot(j, "asset.crystal__crystal")));
        Files.writeString(presets.resolve("local.yml"), template.replace("id: crystal_demo", "id: local")
                .replace("mounts:\n", "mounts:\n  extension: {use: 'default:extra', assets: {coins: 'default:coins'}}\n"));
        for (String bad : new String[]{
                "{id: extra, instances: {test: {use: 'ob:passive'}}, math: {formulas: {x: math.y, y: math.x}}}",
                "{id: extra, instances: {tokens: {use: 'ob:currency', local: tokens, with: {scope: run, name: X, market: {product: 60}}}}}",
                "{id: extra, instances: {first: {use: 'ob:currency', local: coins, with: {name: X}}, second: {use: 'ob:currency', local: coins, with: {name: Y}}}}",
                "{id: extra, instances: {invalid: {use: 'ob:passive', local: invalid, with: {modifiers: [{channel: stat.mining_speed, op: multiply, value: -1}]}}}}",
                "{id: extra, instances: {invalid: {use: 'ob:passive', local: invalid, with: {modifiers: [stat.mining_speed * 2]}}}}",
                "{id: extra, instances: {free: {use: 'ob:per-block', local: free, with: {cost: [{asset: coins, amount: 'cycle.rank == 6 ? 0 : 2'}], cap: 2}}}}",
                "{id: extra, instances: {wrong_target: {use: 'ob:passive', local: wrong_target, with: {modifiers: [{channel: stat.cost_multiplier, target: fever, op: multiply, value: 0.9}]}}}}",
                "{id: extra, instances: {wrong_gauge: {use: 'ob:passive', local: wrong_gauge, with: {modifiers: [{channel: stat.gauge_duration, target: overclock, op: add, value: 5}]}}}}",
                "{id: extra, instances: {broken: {use: 'ob:level', local: broken, with: {cap: 1, cost: [{asset: unknown, amount: 1}]}}}}",
                "{id: extra, instances: {dual_act: {use: 'ob:level', local: dual_act, with: {cap: 1, cost: [{asset: coins, amount: 1}], actions: ['message: x'], enhance: {chance: 0.5, pity: {cap: 10, gain: 5}}}}}}",
                "{id: extra, instances: {bad: {use: 'ob:dungeon', local: bad, with: {world: end, cost: [{asset: coins, amount: 1}], waves: []}}}}",
                "{id: extra, instances: {invalid: {use: 'ob:passive', local: invalid, enabled: false, with: {triggers: [{'on': before-mine, chance: 2, grants: [{kind: progress, value: 1}]}]}}}}",
                "{id: extra, instances: {neg: {use: 'ob:level', local: neg, with: {cap: 1, cost: [{asset: coins, amount: 'cycle.rank == 5 ? -1 : 1'}]}}}}",
                "{id: extra, instances: {ghost: {use: 'ob:button', local: ghost, with: {name: Bad, action: act upgrade nonexistent}}}}",
                "{id: extra, instances: {bad_scope: {use: 'ob:button', local: bad_scope, with: {name: Bad, scope: run, action: help}}}}",
                "{id: extra, instances: {bad_scope: {use: 'ob:menu', local: bad_scope, with: {scope: run}}}}",
                "{id: extra, instances: {bad_mod: {use: 'ob:passive', local: bad_mod, with: {modules: lucky}}}}",
                "id: extra\n{presets: {bad_ext: {extends: [full_challenge]}}}",
                "{id: extra, instances: {bad_abs: {use: 'ob:level', local: bad_abs, with: {abstract: true, cap: 1, cost: [{asset: coins, amount: 1}]}}}}",
                "id: extra\n{presets: {bad_ex: {enable-groups: [classic], exclude: [states.crystal_boost]}}}",
                "{id: extra, instances: {star_dust: {use: 'ob:currency', local: star_dust, with: {name: Star}}, dead_end: {use: 'ob:level', local: dead_end, with: {cap: 3, cost: [{asset: star_dust, amount: 1}]}}}}",
                "id: extra\n{unknown_domain: {a: {b: 1}}}"
        }) {
            Files.writeString(local, bad.replace("{id: extra, instances:", "{id: extra, resources: {coins: {scope: player, name: Gold}}, instances:"));
            assertThrows(RuntimeException.class, loader::prepareReload, bad);
            assertSame(current, loader.get());
        }
    }

    @Test
    void sparseSaveSurvivesRemovedKeysAndChangedSlotOrder() {
        var j = game(CRYSTAL);
        j.write(slot(j, "asset.crystal__crystal"), 4367);
        j.write(slot(j, "upgrade.crystal__prism"), 3);
        j.write(slot(j, "state.crystal__flash"), 2);
        var files = OneBlockExamples.files();
        var extension = files.remove(OneBlockExamples.gamePath("crystal"));
        var reduced = OneBlockExamples.rules("full_challenge", files);
        var loaded = game(reduced);
        OneBlockGame.restore(loaded.account, j.playerBytes());
        loaded.restoreRun(j.runBytes());
        files.put("games/other/path.yml", extension);
        OneBlockExamples.extend(files, YamlLoader.parseString("instances: { amber: { use: ob:currency, local: amber, with: { name: A } } }"));
        var after = game(OneBlockExamples.rules("crystal_demo", files));
        OneBlockGame.restore(after.account, loaded.playerBytes());
        after.restoreRun(loaded.runBytes());
        assertEquals(4367, after.read(slot(after, "asset.crystal__crystal")));
        assertEquals(0, after.read(slot(after, "asset.progression__amber")));
        assertEquals(3, after.read(slot(after, "upgrade.crystal__prism")));
        assertEquals(2, after.read(slot(after, "state.crystal__flash")));
        after.resetCycle();
        assertEquals(0, after.read(slot(after, "state.crystal__flash")));
        assertEquals(4367, after.read(slot(after, "asset.crystal__crystal")));
        byte[] corrupt = java.util.Arrays.copyOf(after.playerBytes(), after.playerBytes().length - 1);
        assertThrows(IllegalStateException.class, () -> OneBlockGame.restore(after.account, corrupt));
        assertEquals(4367, after.read(slot(after, "asset.crystal__crystal")));
    }

    @Test
    void sqliteUsesCurrencyIdEvenAfterProductNumbersChange(@TempDir Path dir) {
        var files = OneBlockExamples.files();
        var content = "instances: { amber: { use: ob:currency, local: amber, with: { name: A, market: { product: 30, min: 3, max: 90 } } } }";
        OneBlockExamples.extend(files, YamlLoader.parseString(content));
        try (var db = new OneBlockLedgerTest.Fixture(dir)) {
            db.rules = OneBlockExamples.rules("crystal_demo", files);
            var seller = db.join(db.first, UUID.randomUUID());
            var buyer = db.join(db.second, UUID.randomUUID());
            seller.game.write(slot(seller.game, "asset.progression__amber"), 2);
            buyer.game.set(COINS, 500);
            assertFalse(db.act(seller, Action.SELL, 30, 2));
            assertFalse(db.act(seller, Action.SELL, 30, 91));
            assertTrue(db.act(seller, Action.SELL, 30, 50));
            var lot = db.store.listings(0, seller.game.player).join().getFirst();
            assertEquals("progression__amber", lot.item());
            OneBlockExamples.extend(files, YamlLoader.parseString(content.replace("30", "31")));
            db.rules = OneBlockExamples.rules("crystal_demo", files);
            db.store.acquire(db.second, buyer.game.player);
            assertTrue(db.act(buyer, Action.BUY, 50, lot.id()));
            assertEquals(1, buyer.game.read(slot(buyer.game, "asset.progression__amber")));
            assertEquals(450, buyer.game.get(COINS));
            assertFalse(db.act(buyer, Action.BUY, 50, lot.id()));
            buyer.game.write(slot(buyer.game, "asset.crystal__crystal"), 6);
            var buy = request(OVERWORLD, "crystal prism");
            assertTrue(db.store.decide(buyer, buy).join());
            assertFalse(db.store.decide(buyer, buy).join());
            assertEquals(1, buyer.game.read(slot(buyer.game, "asset.crystal__crystal")));
        }
    }

    @Test
    void triggerProgramsOnlyQueueForActualMiningEventsAndChannelsHaveSeparateTargets() {
        var files = OneBlockExamples.files();
        OneBlockExamples.extend(files, YamlLoader.parseString("""
                instances:
                  echo:
                    use: ob:passive
                    local: echo
                    with:
                      triggers:
                        - on: before-mine
                          when: cycle.lifetime_breaks == 1
                          actions:
                            - 'message: ''<gold>Echo'''
                  mode_act:
                    use: ob:per-run
                    local: mode_act
                    with:
                      cap: 2
                      actions:
                        - 'message: ''<aqua>Mode'''
                """));
        var j = game(OneBlockExamples.rules("crystal_demo", files));
        j.set(RANK, 8);
        j.resetCycle();
        j.write(slot(j, "upgrade.gear__sets"), 3);
        j.write(slot(j, "upgrade.talent__talent"), 2);
        assertEquals(11, j.rules.mechanics.modes.get("overclock__overclock").price(j, 1, false));
        assertEquals(4, j.rules.mechanics.modes.get("crystal__polish").price(j, 2, false));
        assertTrue(OneBlockDecisions.apply(j, new Choice(Action.STATE, 1, 0, OVERWORLD, "progression__mode_act")));
        assertEquals(1, j.programs.size());
        mine(j, 1);
        assertEquals(1, j.programs.size());
        mine(j, 1);
        assertTrue(j.programs.isEmpty());
        mine(j, 198);
        assertEquals(56, j.value("state.fever__fever"));
    }

    @Test
    void conditionalEffectsGeneralLookupSplitGrantAndPrunedHighCapCompileFast() {
        var files = OneBlockExamples.files();
        OneBlockExamples.extend(files, YamlLoader.parseString("""
                instances:
                  shard_a:
                    use: ob:currency
                    local: shard_a
                    with:
                      name: 碎片A
                  shard_b:
                    use: ob:currency
                    local: shard_b
                    with:
                      name: 碎片B
                  synergy:
                    use: ob:passive
                    local: synergy
                    with:
                      modifiers:
                        - channel: stat.progress_step
                          op: multiply
                          value: lookup(math.bonus_curve, input.power - 1)
                          when: input.power >= 2
                      triggers:
                        - on: before-mine
                          when: cycle.lifetime_breaks == 1
                          grants:
                            - kind: split
                              chance: 1.0
                              pass:
                                kind: asset
                                target: shard_a
                                op: add
                                value: 3
                              fail:
                                kind: asset
                                target: shard_b
                                op: add
                                value: 1
                  deep_ladder:
                    use: ob:level
                    local: deep_ladder
                    with:
                      name: 深度天梯
                      cap: min(5000, 100 + cycle.rank * 2)
                      cost:
                        - {asset: coins, amount: "10 + ctx.level + cycle.rank"}
                      enhance:
                        chance: 0.5
                        pity:
                          cap: 100
                          gain: 50
                        on-success:
                          - 'message: ''<green>OK'''
                        on-fail:
                          - 'message: ''<red>NO'''
                math:
                  tables:
                    bonus_curve:
                      - 1
                      - 2
                      - 4
                      - 8
                """));
        String track = OneBlockExamples.gamePath("progression");
        files.put(track, files.get(track).withValue("inputs", merged(files.get(track).section("inputs"), "power", "upgrade")));
        String preset = "presets/full_challenge.yml";
        files.put(preset, files.get(preset).withValue("bindings.progression.inputs", merged(files.get(preset).section("bindings.progression.inputs"), "power", "gear.power")));
        long startNs = System.nanoTime();
        var rules = OneBlockExamples.rules("full_challenge", files);
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertTrue(elapsedMs < 2000, "Pruned high-cap compile took too long: " + elapsedMs + "ms");
        var j = game(rules);
        j.set(RANK, 5);
        j.resetCycle();
        assertEquals(1.0, j.stats().value(OneBlockEffects.Channel.PROGRESS_STEP, 1), 1e-6);
        j.write(slot(j, "upgrade.gear__sets"), 3);
        assertEquals((1.0 + 0.85) * 4.0, j.stats().value(OneBlockEffects.Channel.PROGRESS_STEP, 1), 1e-6);
        mine(j, 1);
        assertEquals(3, j.value("asset.progression__shard_a"));
        assertEquals(0, j.value("asset.progression__shard_b"));
        j.set(COINS, 100);
        assertTrue(OneBlockDecisions.apply(j, new Choice(Action.UPGRADE, 0, 0, OVERWORLD, "progression__deep_ladder")));
        assertEquals(1, j.programs.size());
        j.write(slot(j, "asset.default__0_portal_frame_bound"), 1);
        assertFalse(OneBlockDecisions.apply(j, request(OVERWORLD, "collections melt 1")));
        j.gateOpen = true;
        assertTrue(OneBlockDecisions.apply(j, request(OVERWORLD, "collections melt 1")));
        assertEquals(2, j.value("asset.default__0_stardust"));
    }

    private static java.util.Map<String, Object> merged(com.aether.core.config.YamlSection row, String k, String v) {
        var values = new java.util.LinkedHashMap<>(row.rawMap());
        values.put(k, v);
        return values;
    }
}
