package com.aether.sky.app;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class ProtectionGateTest {
    @Test
    void specificItemsTakePrecedenceOverTradingAndRiding() {
        assertEquals("egg", ProtectionGate.entityKey("VILLAGER_SPAWN_EGG", true, false));
        assertEquals("leash", ProtectionGate.entityKey("LEAD", false, true));
        assertEquals("trade", ProtectionGate.entityKey("AIR", true, false));
        assertEquals("vehicle", ProtectionGate.entityKey("AIR", false, true));
        assertEquals("interact", ProtectionGate.entityKey("AIR", false, false));
    }
}
