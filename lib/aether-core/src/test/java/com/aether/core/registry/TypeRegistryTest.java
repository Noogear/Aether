package com.aether.core.registry;

import com.aether.core.kernel.ResourceScope;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TypeRegistryTest {

    @Test
    void supportsAliasesPriorityOverrideFallbackOwnerCleanupEpochAndResourceScope() {
        TypeRegistry<String> registry = new TypeRegistry<>();
        assertEquals(0L, registry.epoch());
        assertTrue(registry.isEmpty());

        ResourceScope.Registration base = registry.register("CraftEngine", "ce-v1", "aether", 0, List.of("CE", "c_e"));
        long epoch1 = registry.epoch();
        assertTrue(epoch1 > 0L);
        assertEquals("ce-v1", registry.find("craftengine"));
        assertEquals("ce-v1", registry.find("ce"));
        assertEquals("craftengine", registry.primaryKeyOf("CE"));
        assertTrue(registry.contains("c_e"));

        // Higher-priority override shadows both primary key and alias, then falls back cleanly on close
        ResourceScope.Registration override = registry.register("craftengine", "ce-override", "addon", 10, List.of("ce"));
        assertTrue(registry.epoch() > epoch1);
        assertEquals("ce-override", registry.find("craftengine"));
        assertEquals("ce-override", registry.find("ce"));
        assertEquals(1, registry.size());

        // Cached immutable values snapshot & array snapshot return same reference when epoch is unchanged
        List<String> snap1 = registry.values();
        assertSame(snap1, registry.values());
        assertEquals(List.of("ce-override"), snap1);
        String[] arr1 = registry.valuesArray(String[]::new);
        assertSame(arr1, registry.valuesArray(String[]::new));
        assertEquals(1, arr1.length);
        assertEquals("ce-override", arr1[0]);

        override.close();
        override.close(); // idempotent
        assertEquals("ce-v1", registry.find("craftengine"));
        assertEquals("ce-v1", registry.find("ce"));
        assertEquals("ce-v1", registry.valuesArray(String[]::new)[0]);

        // ResourceScope automatically unregisters entries on close
        try (ResourceScope scope = new ResourceScope(err -> { throw new AssertionError(err); })) {
            scope.own(registry.register("pets", "pets-provider", "AetherPets", 5, List.of("pet")));
            scope.own(registry.register("minions", "minions-provider", "AetherMinions", 0, List.of()));
            assertEquals(List.of("pets-provider", "ce-v1", "minions-provider"), registry.values());
        }
        assertNull(registry.find("pets"));
        assertNull(registry.find("pet"));
        assertNull(registry.find("minions"));
        assertEquals(List.of("ce-v1"), registry.values());

        // Owner bulk unregister removes all entries for that owner
        registry.register("shop", "shop-a", "AetherShop", 0, List.of("s"));
        registry.register("auction", "shop-b", "AetherShop", 0, List.of());
        assertEquals(2, registry.unregisterOwner("aethershop"));
        assertFalse(registry.contains("shop"));
        assertFalse(registry.contains("s"));
        assertThrows(NoSuchElementException.class, () -> registry.require("missing"));

        // Unregister by primary key removes all entries & aliases for that key
        assertTrue(registry.unregister("craftengine"));
        assertFalse(registry.unregister("craftengine"));
        assertNull(registry.find("ce"));
        base.close();
        assertTrue(registry.isEmpty());
    }
}
