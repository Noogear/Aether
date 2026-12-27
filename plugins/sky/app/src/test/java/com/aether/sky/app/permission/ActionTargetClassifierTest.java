package com.aether.sky.app.permission;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import org.bukkit.Material;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Villager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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
}
