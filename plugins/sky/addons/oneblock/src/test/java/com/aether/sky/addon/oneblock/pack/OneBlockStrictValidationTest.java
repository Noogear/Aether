package com.aether.sky.addon.oneblock.pack;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.stage.OneBlockConfigCodec;
import com.aether.sky.addon.oneblock.stage.OneBlockSpreadConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class OneBlockStrictValidationTest {
    private static void reject(String instance) {
        var docs = OneBlockExamples.files();
        OneBlockExamples.extend(docs, YamlLoader.parseString("instances:\n  probe: {" + instance + "}"));
        assertThrows(IllegalArgumentException.class, () -> OneBlockExamples.rules("full_challenge", docs), instance);
    }

    @Test
    void disabledDefinitionsStillValidateMappingsReferencesAndFormulas() {
        for (String invalid : new String[]{
                "use: ob:hud, with: {progress: 9}",
                "use: ob:market, with: {batch: 0}",
                "use: ob:button, with: {action: help, name: x, order: -1}",
                "use: ob:route, with: {target: surface, choice: 12}",
                "use: ob:route, with: {target: missing, offers: 3}",
                "use: ob:route, with: {target: surface, home: {when: ctx.unknown}}",
                "use: ob:boost, with: {target: grove, cost: [{asset: coins, amount: ctx.before}]}",
                "use: ob:pity-curve, with: {target: lucky, cap: 10, chance: ctx.invalid}",
                "use: ob:reserve, with: {material: AIR, range: {min: 1, max: 5}}",
                "use: ob:random, with: {chance: 1, pity: 3}",
                "use: ob:passive, with: {triggers: [{on: before-mine, grants: [{kind: progress, value: ctx.gain}]}]}",
                "use: ob:passive, with: {triggers: [{on: before-mine, when: ctx.before, grants: [{kind: progress, value: 1}]}]}",
                "use: ob:passive, with: {modifiers: [{channel: stat.progress_step, op: add, value: ctx.burst}]}",
                "use: ob:passive, with: {modifiers: [{channel: stat.progress_step, op: add, value: ctx.roll}]}",
                "use: ob:passive, with: {modifiers: [{channel: stat.progress_step, op: add, value: stat.yield}]}",
                "use: ob:passive, with: {triggers: [{on: after-mine, when: phase_is(default:absent), grants: [{kind: progress, value: 1}]}]}"
        }) reject("enabled: false, " + invalid);
    }

    @Test
    void disabledTrackAndMountCannotHideBadConditions() {
        String path = "presets/full_challenge.yml";
        var docs = OneBlockExamples.files();
        var preset = docs.get(path).withValue("mounts.nether.enabled", false);
        docs.put(path, preset.withValue("mounts.nether.active-when", "ctx.typo"));
        assertThrows(IllegalArgumentException.class, () -> OneBlockExamples.rules("full_challenge", docs));
        docs.put(path, preset);
        String game = OneBlockExamples.gamePath("nether");
        String initial = OneBlockExamples.text("packs/default/" + game);
        String broken = initial.replaceFirst("default:[a-z_]+", "default:absent");
        assertNotEquals(initial, broken);
        docs.put(game, YamlLoader.parseString(broken));
        assertThrows(IllegalArgumentException.class, () -> OneBlockExamples.rules("full_challenge", docs));
    }

    @Test
    void defaultIsValidatedEvenWithExplicitArgument() {
        String game = OneBlockExamples.gamePath("overclock");
        for (var schema : new String[]{
                "type: int, min: 1, max: 50, default: 70",
                "type: number, min: broken, max: 50, default: 9",
                "type: number, min: 20, max: 1, default: 10",
                "type: int, scope: island, default: 10"
        }) {
            var docs = OneBlockExamples.files();
            var row = docs.get(game);
            var param = row.section("params").keys().iterator().next();
            docs.put(game, row.withValue("params." + param, YamlLoader.parseString("{" + schema + "}").rawMap()));
            assertThrows(IllegalArgumentException.class, () -> OneBlockExamples.rules("full_challenge", docs), schema);
        }
    }

    @Test
    void disabledPhaseAndMilestoneDecodeEveryFieldEvenHeadless() {
        String base = "title: sample\nunlock-at: 0\nentries: [{kind: block, block: DIRT, weight: 1}]\n";
        for (var invalid : new String[]{
                "enabled: false\n" + base.replace("weight: 1", "weight: typo"),
                base + "milestones: [{enabled: false, at: [1], overlay: 9, pool: [{kind: block, block: DIRT}]}]",
                base + "milestones: [{at: [1], offset: 0, pool: [{kind: block, block: DIRT}]}]",
                base.replace("weight: 1", "weight: 1, properties: {a: 1}"),
                base.replace("kind: block, block: DIRT", "kind: event, potions: [{type: speed_typo, duration-ticks: 20}]")
        }) {
            var diag = new ConfigDiagnostics();
            OneBlockConfigCodec.decodePhaseFile("x", YamlLoader.parseString(invalid), diag);
            assertFalse(diag.errors().isEmpty(), invalid);
        }
    }

    @Test
    void anEntryAcceptsOnlyItsOwnFieldsEvenWhenDisabled() {
        for (String item : new String[]{
                "kind: block, block: DIRT, potions: []",
                "kind: event, block: DIRT",
                "kind: event, loot: [{kind: empty, item: stone}]",
                "kind: block, block: DIRT, enabled: false, potions: []"
        }) {
            String yaml = "title: probe\nunlock-at: 0\nentries: [{kind: block, block: DIRT}, {" + item + "}]";
            var diag = new ConfigDiagnostics();
            OneBlockConfigCodec.decodePhaseFile("x", YamlLoader.parseString(yaml), diag, material -> true);
            assertTrue(diag.errors().stream().anyMatch(e -> e.path().startsWith("entries[1].")
                    && e.message().contains("Unknown key")), item + " " + diag.formatReport());
        }
    }

    @Test
    void spreadRejectsAirAndDuplicateNormalizedSources() {
        for (String rules : new String[]{
                "DIRT: {targets: [AIR], result: GRASS_BLOCK}",
                "DIRT: {targets: [DIRT], result: GRASS_BLOCK, decor-blocks: [CAVE_AIR]}",
                "DIRT: {targets: [DIRT], result: STONE}, dirt: {targets: [DIRT], result: STONE}"
        }) {
            var diag = new ConfigDiagnostics();
            OneBlockSpreadConfig.CODEC.decode(YamlLoader.parseString("rules: {" + rules + "}"), diag);
            assertFalse(diag.errors().isEmpty(), rules);
        }
    }

    @Test
    void legacyDialectsAreRejectedInsteadOfBeingIgnored() {
        for (String instance : new String[]{
                "use: ob:trial",
                "use: ob:per_block, with: {cap: 5}",
                "use: ob:passive, with: {effects: []}",
                "use: ob:passive, with: {debug: true}",
                "use: ob:level, with: {cap: 1, cost: {coins: 5}}",
                "use: ob:random, with: {chance: 1, rewards: []}"
        }) reject(instance);
    }

    @Test
    void splitOptionalInputLocalMathBindingsButtonsBoostAndDisabledSharedAreHandledCleanly() {
        var catalog = new OneBlockCatalog();
        catalog.add("demo", "pack", YamlLoader.parseString("""
                namespace: demo
                assets:
                  coins: {kind: currency, scope: player, name: Coins}
                  vault: {kind: currency, scope: island, name: Vault}
                  rare: {kind: currency, scope: player, name: Rare}
                """));
        catalog.add("demo", "games", YamlLoader.parseString("""
                id: split_game
                inputs:
                  bonus: asset
                resources:
                  coins: {name: Coins, scope: player, per-claim: 5}
                math:
                  constants:
                    local_k: 3
                instances:
                  season: {use: 'ob:cycle', with: {cap: 2, req-progress: 20}}
                  world: {use: 'ob:overworld', with: {quota: 20, phases: ['default:plains']}}
                  trigger:
                    use: 'ob:passive'
                    with:
                      triggers:
                        - on: after-mine
                          grants:
                            - {kind: asset, target: coins, op: add, value: 'math.local_k + math.global_k'}
                            - kind: split
                              chance: 0.5
                              pass: {kind: asset, target: input.bonus, op: add, value: 1}
                              fail: {kind: asset, target: coins, op: add, value: 1}
                """));
        catalog.add("demo", "presets", YamlLoader.parseString("""
                id: ok
                math:
                  constants:
                    global_k: 4
                mounts:
                  g: {use: 'demo:split_game'}
                """));
        var pack = new OneBlockPack("demo:ok", OneBlockExamples.FULL.phases, catalog.assemble("demo:ok"));
        var game = new OneBlockGame(java.util.UUID.randomUUID(), java.util.UUID.randomUUID(), pack, new OneBlockGame.Account());
        OneBlockPipeline.mine(game, OneBlockGame.Role.OVERWORLD);
        assertEquals(7, game.value("asset.g__coins"));

        reject("use: ob:button, with: {action: help, name: 'default:missing_label'}");

        var dupBoard = OneBlockExamples.files();
        dupBoard.put("presets/vanilla.yml", dupBoard.get("presets/vanilla.yml").withValue("mounts.hud",
                java.util.Map.of("use", "default:hud", "optional", true, "board", "main")));
        assertThrows(IllegalArgumentException.class, () -> OneBlockExamples.rules("vanilla", dupBoard));

        var badBinding = OneBlockExamples.files();
        var badSection = YamlLoader.parseString("ghost: {unknown: 1}").rawMap();
        var merged = new java.util.LinkedHashMap<>(badBinding.get("presets/vanilla.yml").section("bindings").rawMap());
        merged.putAll(badSection);
        badBinding.put("presets/vanilla.yml", badBinding.get("presets/vanilla.yml").withValue("bindings", merged));
        assertThrows(IllegalArgumentException.class, () -> OneBlockExamples.rules("vanilla", badBinding));

        var badBoost = new OneBlockCatalog();
        badBoost.add("b", "pack", YamlLoader.parseString("""
                namespace: b
                assets:
                  coins: {kind: currency, scope: player, name: Coins}
                  dust: {kind: currency, scope: player, name: Dust}
                """));
        badBoost.add("b", "games", YamlLoader.parseString("""
                id: g
                resources:
                  coins: {name: Coins, scope: player, per-claim: 5}
                  dust: {name: Dust, scope: player}
                instances:
                  season: {use: 'ob:cycle', with: {cap: 2, req-progress: 20}}
                  world: {use: 'ob:overworld', with: {quota: 20, phases: ['default:plains']}}
                  r:
                    use: 'ob:realm'
                    with:
                      name: R
                      world: overworld
                      blocks: 5
                      phases: ['default:plains']
                      cost: [{asset: coins, amount: 1}]
                      boost: {cost: [{asset: dust, amount: 1}]}
                """));
        badBoost.add("b", "presets", YamlLoader.parseString("id: p\nmounts: {g: {use: 'b:g'}}"));
        assertThrows(IllegalArgumentException.class, () -> new OneBlockPack("b:p", OneBlockExamples.FULL.phases, badBoost.assemble("b:p")));

        var disabledShared = new OneBlockCatalog();
        disabledShared.add("s", "pack", YamlLoader.parseString("namespace: s"));
        disabledShared.add("s", "games", YamlLoader.parseString("""
                id: g
                instances:
                  season: {use: 'ob:cycle', with: {cap: 2, req-progress: 20}}
                  world: {use: 'ob:overworld', with: {quota: 20, phases: ['default:plains']}}
                  vault: {use: 'ob:currency', enabled: false, with: {name: Vault, scope: island}}
                  coins: {use: 'ob:currency', with: {name: Coins, scope: player}}
                  pay:
                    use: 'ob:recipe'
                    with:
                      name: Pay
                      cap: 1
                      grants: [{kind: asset, target: coins, op: add, value: 'asset.vault + 1'}]
                entries:
                  pay: {to: pay.buy, access: island-member}
                """));
        disabledShared.add("s", "presets", YamlLoader.parseString("id: p\nmounts: {g: {use: 's:g'}}"));
        var sharedPack = new OneBlockPack("s:p", OneBlockExamples.FULL.phases, disabledShared.assemble("s:p"));
        var sj = new OneBlockGame(java.util.UUID.randomUUID(), java.util.UUID.randomUUID(), sharedPack, new OneBlockGame.Account());
        sj.sharedLoaded = true;
        sj.shared.put("g__vault", 99L);
        var recipe = sharedPack.mechanics.recipes.get("g__pay");
        assertTrue(recipe.apply(sj, 1));
        assertEquals(1, sj.value("asset.g__coins"));

        var badStandalone = OneBlockExamples.files();
        String assist = OneBlockExamples.gamePath("assist");
        badStandalone.put(assist, badStandalone.get(assist).withValue("standalone.entries.trial", java.util.Map.of("to", "arena.enter")));
        assertThrows(IllegalArgumentException.class, () -> OneBlockExamples.rules("full_challenge", badStandalone));
    }
}
