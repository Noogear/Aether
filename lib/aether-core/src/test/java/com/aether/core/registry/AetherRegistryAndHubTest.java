package com.aether.core.registry;

import com.aether.core.kernel.ResourceScope;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherRegistryAndHubTest {

    @Test
    void assetKeyNormalizesValidatesAndFormatsShortKey() {
        AssetKey def = AssetKey.parse("  CraftEngine ");
        assertEquals("aether", def.namespace());
        assertEquals("craftengine", def.path());
        assertEquals("aether:craftengine", def.asString());
        assertEquals("craftengine", def.shortKey());

        AssetKey custom = AssetKey.parse("My_Plugin:items/Ruby-Gem.1");
        assertEquals("my_plugin", custom.namespace());
        assertEquals("items/ruby-gem.1", custom.path());
        assertEquals("my_plugin:items/ruby-gem.1", custom.shortKey());
        assertEquals(custom, AssetKey.of("my_plugin", "items/ruby-gem.1"));
        assertEquals(custom.hashCode(), AssetKey.of("my_plugin", "items/ruby-gem.1").hashCode());

        assertNull(AssetKey.tryParse(null));
        assertNull(AssetKey.tryParse("   "));
        assertNull(AssetKey.tryParse("bad space"));
        assertNull(AssetKey.tryParse("a:b:c"));
        assertThrows(IllegalArgumentException.class, () -> AssetKey.parse("invalid key"));
    }

    @Test
    void holderRebindsInPlaceSupportsAliasesOverridesAndScopeCleanup() {
        AetherRegistry<String> registry = AetherRegistry.create("providers");
        assertEquals(0L, registry.epoch());
        assertEquals(0, registry.size());

        Holder<String> ceHolder = registry.holder("craftengine");
        assertFalse(ceHolder.isBound());
        assertNull(ceHolder.valueOrNull());
        assertThrows(IllegalStateException.class, ceHolder::value);

        ResourceScope.Registration base = registry.register("CraftEngine", "ce-v1", "aether", 0, List.of("CE", "c_e"));
        assertTrue(ceHolder.isBound());
        assertEquals("ce-v1", ceHolder.value());
        assertEquals("craftengine", registry.primaryKeyOf("CE"));
        assertTrue(registry.contains("c_e"));

        ResourceScope.Registration override = registry.register("craftengine", "ce-override", "addon", 10, List.of("ce"));
        assertSame(ceHolder, registry.findHolder("ce"));
        assertEquals("ce-override", ceHolder.value());
        assertEquals(1, registry.size());

        List<String> snap1 = registry.values();
        assertSame(snap1, registry.values());
        String[] arr1 = registry.valuesArray(String[]::new);
        assertSame(arr1, registry.valuesArray(String[]::new));
        assertEquals("ce-override", arr1[0]);

        override.close();
        override.close();
        assertEquals("ce-v1", ceHolder.value());

        try (ResourceScope scope = new ResourceScope(err -> { throw new AssertionError(err); })) {
            scope.own(registry.register(AssetKey.aether("pets"), "pets-provider", "AetherPets", 5, List.of(AssetKey.aether("pet"))));
            scope.own(registry.register("minions", "minions-provider"));
            assertEquals(List.of("pets-provider", "ce-v1", "minions-provider"), registry.values());
        }
        assertNull(registry.find("pets"));
        assertNull(registry.find("pet"));
        assertNull(registry.find("minions"));

        registry.register("shop", "shop-a", "AetherShop", 0, List.of("s"));
        registry.register("auction", "shop-b", "AetherShop", 0, List.of());
        assertEquals(2, registry.unregisterOwner("aethershop"));
        assertThrows(NoSuchElementException.class, () -> registry.require("missing"));

        assertTrue(registry.unregister("craftengine"));
        assertFalse(registry.unregister("craftengine"));
        assertFalse(ceHolder.isBound());
        assertNull(ceHolder.valueOrNull());
        base.close();
        assertEquals(0, registry.size());
    }

    @Test
    void registryHubManagesTypedRegistriesAttachPreservesExternalAndClosesOwned() {
        RegistryKey<String> k1 = RegistryKey.of("aether:alpha", String.class);
        RegistryKey<Integer> k2 = RegistryKey.of("aether:beta", Integer.class);
        RegistryKey<String> extKey = RegistryKey.of("aether:ext", String.class);
        RegistryKey<Integer> wrongType = RegistryKey.of("aether:alpha", Integer.class);

        AetherRegistry<String> external = new AetherRegistry<>(extKey);
        external.register("keep", "alive");

        try (RegistryHub hub = new RegistryHub()) {
            AetherRegistry<String> alpha = hub.getOrCreate(k1);
            assertThrows(IllegalStateException.class, () -> hub.find(wrongType));
            AetherRegistry<Integer> beta = hub.getOrCreate(k2);
            assertSame(beta, hub.registry(k2));
            assertSame(external, hub.attach(extKey, external));

            for (int i = 0; i < 10; i++) {
                alpha.register("item_" + i, "v" + i, i % 2 == 0 ? "modA" : "modB", 0, List.of());
            }
            beta.register("one", 1, "modA", 0, List.of());
            assertEquals(3, hub.size());

            List<RegistrySnapshot> snapshots = hub.inspectAll();
            assertEquals(3, snapshots.size());
            assertEquals(AssetKey.aether("alpha"), snapshots.get(0).id());
            assertEquals(10, snapshots.get(0).size());
            assertEquals(8, snapshots.get(0).sampleKeys().size());
            assertEquals(AssetKey.aether("beta"), snapshots.get(1).id());

            assertEquals(6, hub.unregisterOwner("modA"));
            assertEquals(5, alpha.size());
            assertEquals(0, beta.size());
        }
        assertEquals("alive", external.find("keep"));
    }

    @Test
    void registerFailsFastOnNullsBlankOwnerDeduplicatesAliasesAndSupportsCustomDefaultNamespace() {
        AssetKey mcSound = AssetKey.tryParse("  UI.Button.Click ", "minecraft");
        assertEquals(AssetKey.of("minecraft", "ui.button.click"), mcSound);
        assertEquals(AssetKey.of("custom", "sfx/hit"), AssetKey.tryParse("Custom:Sfx/Hit", "minecraft"));
        assertNull(AssetKey.tryParse(":missing_ns", "minecraft"));
        assertNull(AssetKey.tryParse("missing_path:", "minecraft"));
        assertNull(AssetKey.tryParse(null, "minecraft"));
        assertThrows(IllegalArgumentException.class, () -> AssetKey.tryParse("ok", "bad ns"));

        AetherRegistry<String> registry = AetherRegistry.create("validation");
        registry.register("Alpha", "v1", "  MyMod ", 1, List.of("alpha", "a1", "A1", "a2"));
        AetherRegistry.Entry<String> entry = registry.entries().getFirst();
        assertEquals("mymod", entry.owner());
        assertEquals(List.of(AssetKey.aether("a1"), AssetKey.aether("a2")), entry.aliases());
        assertThrows(UnsupportedOperationException.class, () -> entry.aliases().add(AssetKey.aether("x")));

        assertThrows(NullPointerException.class, () -> registry.register((AssetKey) null, "v"));
        assertThrows(NullPointerException.class, () -> registry.register("k", null));
        assertThrows(IllegalArgumentException.class, () -> registry.register("k", "v", "   ", 0, List.of()));
        assertThrows(NullPointerException.class, () -> registry.register("k", "v", "mod", 0, null));
        assertThrows(NullPointerException.class, () ->
                registry.register("k", "v", "mod", 0, Collections.singletonList((String) null)));
    }
}
