package com.aether.sky.app.config;

import com.aether.sky.api.Island;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.core.config.YamlLoader;
import com.aether.sky.app.config.SkyConfig.Rescue;
import com.aether.sky.app.config.SkyConfig.RescueMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class SkyConfigTest {
    @Test
    void distributedConfigAndImplicitDefaultsAgree(@TempDir Path root) {
        var codec = SkyConfig.codec(root);
        var shipped = codec.decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/config.yml")));
        var defaults = codec.decodeOrThrow(YamlLoader.parseString("{}"));
        assertEquals(defaults.economy(), shipped.economy());
        assertEquals(defaults.costs(), shipped.costs());
        assertEquals(defaults.commands(), shipped.commands());
        assertEquals(defaults.teleport(), shipped.teleport());
        assertEquals(defaults.feedback(), shipped.feedback());
        assertEquals(defaults.limits(), shipped.limits());
        assertEquals(defaults.worlds(), shipped.worlds());
        assertEquals(defaults.retention(), shipped.retention());
        assertEquals(defaults.features(), shipped.features());
        assertEquals(0, shipped.storage().autoBackupMinutes());
        assertEquals(-66, shipped.teleport().rescue().threshold(-66));
    }

    @Test
    void configuredModesHaveExplicitFallbacks() {
        UUID current = UUID.randomUUID();
        UUID own = UUID.randomUUID();
        var policy = SkyConfig.TELEPORT_CODEC.decodeOrThrow(YamlLoader.parseString("""
                void-rescue-mode: CURRENT_OR_OWN
                void-rescue-members-only: true
                void-teleport-y: -42
                visitor-blocked-commands: ["/Minecraft:Teleport", "ban"]
                """));
        assertEquals(-42, policy.rescue().threshold(-66));
        assertEquals(com.aether.gameplay.teleport.SafeTeleportService.Platform.NETHERRACK,
                policy.options(org.bukkit.World.Environment.NETHER, true, false).platform());
        assertEquals(own, policy.rescue().destination(current, own));
        assertNull(policy.rescue().destination(current, null));
        assertTrue(policy.restrictions().visitors().contains(SkyConfig.Restrictions.label("/minecraft:TELEPORT Alex")));
        assertEquals(current, Rescue.DEFAULT.destination(current, own));
        assertEquals(own, Rescue.DEFAULT.destination(null, own));
        assertNull(new Rescue(true, 0, RescueMode.SPAWN, false, 0).destination(current, own));
        assertEquals(own, new Rescue(true, 0, RescueMode.OWN_ISLAND, false, 0).destination(current, own));
        assertEquals(current, new Rescue(true, 0, RescueMode.CURRENT_ISLAND, false, 0).destination(current, own));
    }

    @Test void coreFeesCombineOnlyTheSelectedActionAndNeverWrap(@TempDir Path root) {
        var config = SkyConfig.codec(root).decodeOrThrow(YamlLoader.parseString("""
                costs:
                  create-island-minor: 50
                  create-home-minor: 10
                  reset-minor: 20
                """));
        assertEquals(150, config.costs().blueprint(100, false));
        assertEquals(120, config.costs().blueprint(100, true));
        assertEquals(10, config.costs().createHomeMinor());
        assertThrows(ArithmeticException.class, () -> config.costs().blueprint(Long.MAX_VALUE, false));
        var currency = config.economy().currency();
        assertEquals(50, config.economy().preview(50, false));
        assertEquals(0, new SkyConfig.Economy(currency, false, true).preview(50, true));
        assertEquals(0, new SkyConfig.Economy(currency, true, false).preview(50, false));
        assertEquals(50, new SkyConfig.Economy(currency, true, false).preview(50, true));
        assertThrows(IllegalArgumentException.class, () -> config.economy().preview(-1, true));
    }

    @Test void spawnBoxUsesInclusiveBlockCoordinatesAcrossGridBorders() {
        var worlds = IslandWorlds.CODEC.decodeOrThrow(YamlLoader.parseString("""
                spawn-region: {enabled: true, world: sky, min-x: -32, max-x: 32, min-z: -10, max-z: 47}
                reserved-grid-slots: [1, 42, 42]
                lazy-paste-extra-dimensions: false
                world-default-settings: {interact: true, place: false}
                """));
        var region = worlds.spawn();
        assertTrue(region.contains("sky", -32, 47));
        assertFalse(region.contains("other", -32, 47));
        assertFalse(region.contains("sky", 33, 47));
        assertTrue(region.overlaps(new Island.Area(1, 0, 3, 3, 3, 80)));
        assertFalse(region.overlaps(new Island.Area(1, 0, 4, 3, 3, 80)));
        assertTrue(worlds.reserved().test(42L));
        assertFalse(worlds.reserved().test(43L));
        assertFalse(worlds.lazy());
        assertTrue(worlds.outside().defaults().contains(Key.INTERACT));
        assertFalse(worlds.outside().defaults().contains(Key.PLACE));
        assertThrows(IllegalArgumentException.class, () -> new IslandWorlds.Spawn(true, "*", 1, 0, 0, 0));
    }

    @Test void worldPolicyReportsConfigurationErrorsBeforeApplyingRules() {
        for (String invalid : java.util.List.of("world-default-settings: {fake-key: true}",
                "default-world-game-rules: {random_tick_speed: 2147483648}",
                "default-world-game-rules: {random_tick_speed: abc}",
                "default-world-game-rules: {keepInventory: true}",
                "default-world-game-rules: {keep_inventory: true, 'minecraft:keep_inventory': false}")) {
            assertThrows(com.aether.core.config.ConfigDiagnostics.ValidationException.class,
                    () -> IslandWorlds.CODEC.decodeOrThrow(YamlLoader.parseString(invalid)));
        }
        var config = IslandWorlds.CODEC.decodeOrThrow(YamlLoader.parseString(
                "default-world-game-rules: {keep_inventory: true, random_tick_speed: 2}"));
        assertEquals(true, config.gameRules().get(org.bukkit.NamespacedKey.minecraft("keep_inventory")));
        assertEquals(2, config.gameRules().get(org.bukkit.NamespacedKey.minecraft("random_tick_speed")));
    }
}
