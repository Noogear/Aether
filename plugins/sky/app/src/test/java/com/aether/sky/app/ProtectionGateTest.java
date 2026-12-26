package com.aether.sky.app;

import com.aether.gameplay.protection.ProtectionAction;
import com.aether.sky.app.policy.ActionTargetClassifier;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

final class ProtectionGateTest {
    @Test
    void standardClassifierRoutesUseItemsContainersBlocksAndCustomActions() {
        var classifier = ActionTargetClassifier.compile(ProtectionRuleConfig.standard());
        assertEquals("egg", classifier.classifyUseItem(null, Material.VILLAGER_SPAWN_EGG, null).primary());
        assertEquals("leash", classifier.classifyUseItem(null, Material.LEAD, null).primary());
        assertNull(classifier.classifyUseItem(null, Material.AIR, null));
        assertEquals("container", classifier.classifyContainer(null).primary());
        assertEquals("door", classifier.classifyInteractMaterial(Material.OAK_DOOR).primary());
        assertEquals("redstone", classifier.classifyInteractMaterial(Material.REPEATER).primary());
        assertEquals("place", classifier.classifyCustomBlockAction(ProtectionAction.FURNITURE_PLACE, null).primary());
        assertEquals("furniture", classifier.classifyCustomBlockAction(ProtectionAction.FURNITURE_PLACE, null).secondary());
    }
}
