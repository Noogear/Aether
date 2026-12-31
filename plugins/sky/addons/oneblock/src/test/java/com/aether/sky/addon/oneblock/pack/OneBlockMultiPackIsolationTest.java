package com.aether.sky.addon.oneblock.pack;

import com.aether.core.config.YamlLoader;
import com.aether.sky.addon.oneblock.OneBlockExamples;
import com.aether.sky.addon.oneblock.game.OneBlockGame;
import com.aether.sky.addon.oneblock.game.OneBlockPipeline;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class OneBlockMultiPackIsolationTest {
    private static void environment(OneBlockCatalog books, String ns, String source, int radius) {
        books.add(ns, "pack", YamlLoader.parseString("namespace: " + ns));
        var phase = YamlLoader.parseString("""
                id: cove
                title: cove
                unlock-at: 0
                entries: [{kind: block, block: DIRT, weight: 1}]
                """);
        books.add(ns, "phase", OneBlockCatalog.phase(ns, "cove", phase));
        books.add(ns, "spread", YamlLoader.parseString("view-radius: " + radius + "\nrules: {"
                + source + ": {targets: [DIRT], result: GRASS_BLOCK}}"));
        books.language(ns, "zh_cn", YamlLoader.parseString("welcome: " + ns));
        books.add(ns, "presets", YamlLoader.parseString("id: solo\nmounts: {}"));
    }

    @Test
    void unrelatedPacksDoNotAlterTheCompiledContractOrItsRestoredWorld() {
        var books = new OneBlockCatalog();
        environment(books, "east", "GRASS_BLOCK", 8);
        environment(books, "west", "STONE", 16);
        var presets = books.compile();
        var east = presets.get("east:solo");
        var west = presets.get("west:solo");
        var only = new OneBlockCatalog();
        environment(only, "east", "GRASS_BLOCK", 8);
        assertArrayEquals(only.compile().get("east:solo").contract, east.contract);
        var contracts = new OneBlockContract();
        var restored = contracts.resolve(east.contract, west);
        assertEquals(1, restored.phases.phases().size());
        assertEquals("east:cove", restored.route.phase(0).id());
        assertEquals(8, restored.spread.viewRadius());
        assertEquals(16, west.spread.viewRadius());
        assertNotNull(restored.spread.ruleFor(Material.GRASS_BLOCK));
        assertNull(restored.spread.ruleFor(Material.STONE));
        assertNotNull(restored.translation(null, "east:welcome"));
        assertNull(restored.translation(null, "west:welcome"));
        assertThrows(IllegalStateException.class, () -> contracts.resolve(new byte[3], west));
        assertThrows(RuntimeException.class, () -> contracts.resolve(Arrays.copyOf(east.contract, east.contract.length - 3), west));
    }

    @Test
    void restoredContractsEvictTheLeastRecentlyUsedPack() {
        var catalog = new OneBlockCatalog();
        for (var name : new String[]{"live", "a", "b", "c", "d", "e"}) environment(catalog, name, "STONE", 16);
        var packs = catalog.compile();
        var current = packs.get("live:solo");
        var cache = new OneBlockContract();
        var a = cache.resolve(packs.get("a:solo").contract, current);
        var b = cache.resolve(packs.get("b:solo").contract, current);
        cache.resolve(packs.get("c:solo").contract, current);
        cache.resolve(packs.get("d:solo").contract, current);
        assertSame(a, cache.resolve(a.contract, current));
        cache.resolve(packs.get("e:solo").contract, current);
        assertSame(a, cache.resolve(a.contract, current));
        assertNotSame(b, cache.resolve(b.contract, current));
    }

    private static OneBlockPack currency(String args, String schema) {
        var catalog = new OneBlockCatalog();
        catalog.add("kit", "pack", YamlLoader.parseString("""
                namespace: kit
                exports: {features: [gift]}
                assets:
                  token: {kind: currency, scope: player, name: Internal}
                """));
        catalog.add("port", "pack", YamlLoader.parseString("""
                namespace: port
                requires: [kit]
                assets:
                  token: {kind: currency, scope: player, name: Local}
                """));
        catalog.add("kit", "features", YamlLoader.parseString("""
                id: gift
                params:
                  money: {type: currency, scope: player, default: token}
                inputs:
                  pay:
                    grants: [{kind: asset, target: {ref: param.money}, op: add, value: 2}]
                """ + schema));
        catalog.add("port", "games", YamlLoader.parseString("""
                id: game
                instances:
                  season: {use: 'ob:cycle', with: {cap: 2, req-progress: 20}}
                  gift: {use: 'kit:gift', with: {%s}}
                links:
                  plus: {from: 'ob:after-mine', to: gift.pay}
                """.formatted(args)));
        catalog.add("port", "presets", YamlLoader.parseString("id: play\nmounts: {alpha: {use: 'port:game'}}"));
        return new OneBlockPack("port:play", OneBlockExamples.FULL.phases, catalog.assemble("port:play"));
    }

    private static long earned(String args, String asset) {
        var j = new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), currency(args, ""), new OneBlockGame.Account());
        OneBlockPipeline.mine(j, OneBlockGame.Role.OVERWORLD);
        return j.value("asset." + asset);
    }

    @Test
    void defaultsResolveInTheAuthorNamespaceAndUnexportedAssetsArePrivate() {
        assertEquals(2, earned("", "kit__0_token"));
        assertEquals(2, earned("money: token", "port__0_token"));
        for (String invalid : new String[]{"kit:token", "kit__0_token", "secret"}) {
            assertThrows(IllegalArgumentException.class, () -> currency("money: " + invalid, ""), invalid);
        }
    }

    @Test
    void disconnectedPortsAreValidatedBeforeInlining() {
        assertThrows(IllegalArgumentException.class, () -> currency("", "  extra: {args: {qty: {type: int, min: 10, max: 5}}}"));
        assertThrows(IllegalArgumentException.class, () -> currency("", "  extra: {args: {qty: {type: word}}}"));
        assertThrows(IllegalArgumentException.class, () -> currency("", "outputs: {spare: {delivery: ignored}}"));
    }

    @Test
    void overriddenDefaultWalletDoesNotMaterializeAndExportedEnvironmentWorksAcrossPacks() {
        var catalog = new OneBlockCatalog();
        catalog.add("kit", "pack", YamlLoader.parseString("""
                namespace: kit
                exports: {features: [gift], environments: [field]}
                assets:
                  token: {kind: currency, wallet: true, scope: player, name: KitWallet}
                """));
        catalog.add("kit", "environments", YamlLoader.parseString("""
                id: field
                resources:
                  coins: {name: Coins, scope: player}
                instances:
                  cycle: {use: 'ob:cycle', with: {cap: 2, req-progress: 20}}
                  surface: {use: 'ob:overworld', with: {quota: 20, phases: ['default:plains']}}
                  payout:
                    use: 'ob:passive'
                    with:
                      triggers:
                        - on: after-mine
                          grants: [{kind: asset, target: coins, op: add, when: 'shared.coins', value: 3}]
                """));
        catalog.add("kit", "features", YamlLoader.parseString("""
                id: gift
                params:
                  money: {type: currency, scope: player, default: token}
                inputs:
                  pay:
                    grants: [{kind: asset, target: {ref: param.money}, op: add, value: 2}]
                """));
        catalog.add("port", "pack", YamlLoader.parseString("""
                namespace: port
                requires: [kit]
                assets:
                  wallet: {kind: currency, wallet: true, scope: player, name: PortWallet}
                """));
        catalog.add("port", "games", YamlLoader.parseString("""
                id: side
                environment: 'kit:field'
                instances:
                  gift: {use: 'kit:gift', with: {money: wallet}}
                links:
                  plus: {from: 'ob:after-mine', to: gift.pay}
                """));
        catalog.add("port", "presets", YamlLoader.parseString("""
                id: play
                mounts:
                  main_g: {use: 'port:side'}
                bindings:
                  environment:
                    assets: {coins: 'port:wallet'}
                """));
        var pack = new OneBlockPack("port:play", OneBlockExamples.FULL.phases, catalog.assemble("port:play"));
        assertFalse(pack.symbols.assets.containsKey("kit__0_token"));
        var j = new OneBlockGame(UUID.randomUUID(), UUID.randomUUID(), pack, new OneBlockGame.Account());
        OneBlockPipeline.mine(j, OneBlockGame.Role.OVERWORLD);
        assertEquals(5, j.value("asset.port__0_wallet"));
    }
}
