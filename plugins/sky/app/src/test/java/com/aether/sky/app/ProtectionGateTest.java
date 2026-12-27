package com.aether.sky.app;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.gameplay.protection.ProtectionAction;
import com.aether.sky.api.Island;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Villager;
import org.bukkit.event.block.BlockFromToEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ProtectionGateTest {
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

    @Test
    void directionalFlowAvoidsBlockLookupAndExplicitTargetsUseRealCoordinates() {
        var area = new Island.Area(0, 0, 32, 3, 15, 80);
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "demo", area, "classic", 1);
        var entry = new IslandGridDirectory.Entry(island, null, IslandGridDirectory.Phase.ACTIVE);
        int x = area.minX();
        var source = block(x);
        assertTrue(WorldRules.containsFlow(entry, new BlockFromToEvent(source, BlockFace.DOWN), x, 0));
        assertTrue(WorldRules.containsFlow(entry, new BlockFromToEvent(source, BlockFace.EAST), x, 0));
        assertFalse(WorldRules.containsFlow(entry, new BlockFromToEvent(source, BlockFace.WEST), x, 0));
        assertFalse(WorldRules.containsFlow(entry, new BlockFromToEvent(source, block(x - 1)), x, 0));
        assertTrue(WorldRules.containsFlow(entry, new BlockFromToEvent(source, block(x + 1)), x, 0));
    }

    private static Block block(int x) {
        return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[]{Block.class},
                (p, method, args) -> switch (method.getName()) {
                    case "getX" -> x;
                    case "getZ" -> 0;
                    default -> throw new AssertionError(method);
                });
    }
}
