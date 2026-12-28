package com.aether.sky.app.permission;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.api.ProtectionRuleRegistry.ActionSlot;
import java.util.List;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Villager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertSame;

final class ActionTargetClassifierTest {
    @Test
    void standardClassifierRoutesUseItemsContainersBlocksAndCustomActions(@TempDir Path folder) {
        var classifier = ActionTargetClassifier.compile(ProtectionRuleConfig.standard(), PolicyAndClassifierTest.builtinFlags(folder));
        assertEquals("egg", classifier.classifyUseItem(null, Material.VILLAGER_SPAWN_EGG, null).primary().key());
        assertEquals("leash", classifier.classifyUseItem(null, Material.LEAD, null).primary().key());
        assertNull(classifier.classifyUseItem(null, Material.AIR, null));
        assertEquals("container", classifier.classifyContainer(null).primary().key());
        assertEquals("door", classifier.classifyInteractMaterial(Material.OAK_DOOR).primary().key());
        assertEquals("redstone", classifier.classifyInteractMaterial(Material.REPEATER).primary().key());
        assertEquals("place", classifier.classifyCustomBlockAction(ProtectionAction.FURNITURE_PLACE, null).primary().key());
        assertEquals("furniture", classifier.classifyCustomBlockAction(ProtectionAction.FURNITURE_PLACE, null).secondary().key());
    }

    @Test
    void specificAndArchetypeRulesFollowConfigurationOrder(@TempDir Path folder) {
        var diag = new ConfigDiagnostics();
        var cfg = ProtectionRuleConfig.parse(YamlLoader.parseString("""
                interact-entity:
                  - {targets: ["@villager"], permission: trade}
                  - {targets: [VILLAGER], permission: door}
                open-container:
                  - {targets: [VILLAGER], permission: custom}
                  - {targets: ["@villager"], permission: trade}
                """), diag);
        diag.throwIfErrors("entity targets");
        var classifier = ActionTargetClassifier.compile(cfg, PolicyAndClassifierTest.builtinFlags(folder));
        var target = (Villager) Proxy.newProxyInstance(Villager.class.getClassLoader(), new Class<?>[]{Villager.class},
                (p, method, args) -> {
                    if (method.getName().equals("getType")) return EntityType.VILLAGER;
                    throw new AssertionError(method);
                });
        assertEquals("trade", classifier.classifyInteractEntity(target, null, Material.AIR, null).primary().key());
        assertEquals("custom", classifier.classifyContainer(target).primary().key());
    }

    @Test void runtimeRulesPublishOnlyAfterValidationAndRespectConfiguredTargets(@TempDir Path folder) {
        var flags = PermissionFixture.loaded(folder);
        var policy = flags.policy(0);
        var base = policy.classifier();
        var rules = flags.rules();
        assertEquals("break", base.projectile(Material.TNT).primary().key());
        assertEquals("door", base.projectile(Material.OAK_TRAPDOOR).primary().key());
        assertEquals("button", base.projectile(Material.STONE_BUTTON).primary().key());
        assertEquals("redstone", base.projectile(Material.WAXED_COPPER_BULB).primary().key());
        assertNull(base.projectile(Material.STONE));
        assertEquals("break", base.classifyPhysical(Material.SNIFFER_EGG, null).primary().key());
        assertThrows(IllegalArgumentException.class,
                () -> rules.register("test:extension", ActionSlot.BREAK, List.of("STONE"), "missing"));
        assertSame(base, policy.classifier());
        try (var h = rules.register("test:extension", ActionSlot.BREAK, List.of("STONE", "HOPPER"), "beacon");
             var p = rules.register("test:hits", ActionSlot.PROJECTILE_HITS, List.of("STONE", "TNT"), "door")) {
            var updated = policy.classifier();
            assertFalse(updated.unrestricted(policy.owner(), 0, ActionSlot.BREAK));
            assertTrue(updated.unrestricted(policy.owner(), 0, ActionSlot.PLACE));
            assertEquals("beacon", updated.classifyBreak(Material.STONE, null).primary().key());
            assertEquals("hopper", updated.classifyBreak(Material.HOPPER, null).primary().key());
            assertEquals("door", updated.projectile(Material.STONE).primary().key());
            assertEquals("break", updated.projectile(Material.TNT).primary().key());
            assertThrows(IllegalArgumentException.class,
                    () -> rules.register("test:hits", ActionSlot.BREAK, List.of("SAND"), "door"));
        }
        assertSame(base, policy.classifier());
        assertEquals("break", base.classifyBreak(Material.STONE, null).primary().key());
    }

    @Test void configuredProjectileTagsAndExemptionsPrecedeRuntimeHits(@TempDir Path folder) {
        var diag = new ConfigDiagnostics();
        var config = ProtectionRuleConfig.parse(YamlLoader.parseString("""
                projectile-tags:
                  - {targets: ["*_PLANKS"], permission: redstone}
                disabled-projectile-tags: [STONE, TNT]
                """), diag);
        diag.throwIfErrors("protection");
        var flags = PermissionFixture.loaded(folder, config);
        try (var rule = flags.rules().register("test:hits", ActionSlot.PROJECTILE_HITS,
                List.of("STONE", "OAK_PLANKS", "DIRT"), "door")) {
            var classifier = flags.policy(0).classifier();
            assertTrue(classifier.projectile(Material.STONE).exempt());
            assertTrue(classifier.projectile(Material.TNT).exempt());
            assertEquals("redstone", classifier.projectile(Material.OAK_PLANKS).primary().key());
            assertEquals("door", classifier.projectile(Material.DIRT).primary().key());
        }
    }

    @Test void exemptionsPreserveBuildPermissionAndIndependentItemChecks(@TempDir Path folder) {
        var diag = new ConfigDiagnostics();
        var config = ProtectionRuleConfig.parse(YamlLoader.parseString("""
                disabled-break: [SPAWNER]
                disabled-interact-block: [BARREL]
                disabled-open-container: [BARREL]
                open-container:
                  - {targets: [TRAPPED_CHEST], permission: redstone}
                  - {targets: [CHEST, BARREL], permission: door}
                disabled-projectile-hits: [BELL]
                bucket-rules:
                  - {targets: [LAVA_BUCKET], permission: place}
                  - {targets: [CAULDRON], permission: container}
                  - {targets: [WATER_BUCKET], permission: "off"}
                """), diag);
        diag.throwIfErrors("protection");
        var c = ActionTargetClassifier.compile(config, PolicyAndClassifierTest.builtinFlags(folder));
        var spawner = c.classifyBreak(Material.SPAWNER, null);
        assertFalse(spawner.exempt());
        assertEquals("break", spawner.primary().key());
        assertTrue(c.classifyInteractMaterial(Material.BARREL).exempt());
        assertTrue(c.blockContainerRules());
        assertTrue(c.classifyContainerMaterial(Material.BARREL).exempt());
        assertEquals("redstone", c.classifyContainerMaterial(Material.TRAPPED_CHEST).primary().key());
        assertEquals("door", c.classifyContainerMaterial(Material.CHEST).primary().key());
        assertEquals("container", c.classifyContainerMaterial(null).primary().key());
        assertEquals("egg", c.classifyUseItem(null, Material.COW_SPAWN_EGG, null).primary().key());
        assertTrue(c.projectile(Material.BELL).exempt());
        assertEquals("place", c.bucket(Material.LAVA_BUCKET, Material.CAULDRON).primary().key());
        assertEquals("container", c.bucket(Material.BUCKET, Material.CAULDRON).primary().key());
        assertTrue(c.bucket(Material.WATER_BUCKET, Material.STONE).exempt());
        assertEquals("bucket", c.bucket(Material.BUCKET, Material.STONE).primary().key());
    }
}
