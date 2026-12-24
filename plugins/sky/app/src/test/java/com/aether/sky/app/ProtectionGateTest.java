package com.aether.sky.app;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class ProtectionGateTest {
    @Test
    void specificItemsTakePrecedenceOverTradingAndRiding() {
        assertEquals("egg", ProtectionGate.entityKey(Material.VILLAGER_SPAWN_EGG, true, false));
        assertEquals("leash", ProtectionGate.entityKey(Material.LEAD, false, true));
        assertEquals("trade", ProtectionGate.entityKey(Material.AIR, true, false));
        assertEquals("vehicle", ProtectionGate.entityKey(Material.AIR, false, true));
        assertEquals("interact", ProtectionGate.entityKey(Material.AIR, false, false));
    }
}
