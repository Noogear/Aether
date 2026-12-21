package com.aether.engine.item;

import net.kyori.adventure.key.Key;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ItemAndInventoryTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void itemSignatureUsesCountIndependentMojangComponentIdentity() {
        var diamond1 = new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND), 1, DataComponentPatch.EMPTY);
        var diamond64 = new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND), 64, DataComponentPatch.EMPTY);
        var namedDiamond = new net.minecraft.world.item.ItemStack(
                Holder.direct(Items.DIAMOND),
                1,
                DataComponentPatch.builder().set(DataComponents.CUSTOM_NAME, Component.literal("Relic")).build()
        );

        ItemSignature sig1 = ItemSignature.ofNms(diamond1, Material.DIAMOND, null);
        ItemSignature sig64 = ItemSignature.ofNms(diamond64, Material.DIAMOND, null);
        ItemSignature sigNamed = ItemSignature.ofNms(namedDiamond, Material.DIAMOND, Key.key("aether", "relic"));

        assertEquals(sig1, sig64);
        assertEquals(sig1.hashCode(), sig64.hashCode());
        assertNotEquals(sig1, sigNamed);
        assertTrue(sig1.matchesNms(diamond64));
        assertFalse(sig1.matchesNms(namedDiamond));
        assertEquals(Key.key("aether", "relic"), sigNamed.craftEngineKey());

        Map<ItemSignature, Long> storage = new HashMap<>();
        storage.put(sig1, 100L);
        storage.merge(sig64, 50L, Long::sum);
        storage.put(sigNamed, 1L);
        assertEquals(150L, storage.get(sig1));
        assertEquals(1L, storage.get(sigNamed));
    }

    @Test
    void inventoryOpsHandlesMergingOverflowExtractionAndPlayerStorageBounds() {
        Inventory chest = fakeInventory(Inventory.class, 3, 64);
        ItemStack diamond = new FakeStack(Material.DIAMOND, 1, 64, "plain");
        ItemStack pearl = new FakeStack(Material.ENDER_PEARL, 1, 16, "pearl");

        assertEquals(192, InventoryOps.availableSpace(chest, diamond));
        assertEquals(48, InventoryOps.availableSpace(chest, pearl));

        // Insert 150 diamonds into 3 slots (64 + 64 + 22)
        assertEquals(0, InventoryOps.insertAmount(chest, diamond, 150));
        assertEquals(150, InventoryOps.countSimilar(chest, diamond));
        assertEquals(42, InventoryOps.availableSpace(chest, diamond));

        // Insert 50 more -> 42 fit, 8 overflow returned
        assertEquals(8, InventoryOps.insertAmount(chest, diamond, 50));
        assertEquals(192, InventoryOps.countSimilar(chest, diamond));

        // Exact atomic removal fails when insufficient without modifying inventory
        ItemMatcher diamondMatcher = ItemMatcher.material(Material.DIAMOND);
        assertFalse(InventoryOps.removeExact(chest, diamondMatcher, 200));
        assertEquals(192, InventoryOps.countMatching(chest, diamondMatcher));

        // Extract 70 -> removes full 64 slot + 6 from next slot
        List<ItemStack> extracted = new ArrayList<>();
        assertEquals(70, InventoryOps.extract(chest, diamondMatcher, 70, extracted::add));
        assertEquals(2, extracted.size());
        assertEquals(64, extracted.get(0).getAmount());
        assertEquals(6, extracted.get(1).getAmount());
        assertEquals(122, InventoryOps.countMatching(chest, diamondMatcher));
        assertNull(chest.getItem(0));
    }

    @Test
    void inventoryOpsProtectsPlayerArmorAndOffhandSlots() {
        Inventory playerInv = fakeInventory(PlayerInventory.class, 41, 64);
        ItemStack helmet = new FakeStack(Material.DIAMOND_HELMET, 1, 1, "armor");
        playerInv.setItem(39, helmet); // armor slot
        playerInv.setItem(40, new FakeStack(Material.SHIELD, 1, 1, "offhand"));

        ItemMatcher any = ItemMatcher.anyOf(
                ItemMatcher.material(Material.DIAMOND_HELMET),
                ItemMatcher.material(Material.SHIELD)
        );
        // Armor & offhand slots (36..40) must be completely invisible to storage operations
        assertEquals(0, InventoryOps.countMatching(playerInv, any));
        assertEquals(0, InventoryOps.remove(playerInv, any, 10));
        assertSame(helmet, playerInv.getItem(39));

        // Storage space only counts slots 0..35 (36 * 64 = 2304)
        ItemStack stone = new FakeStack(Material.STONE, 1, 64, "stone");
        assertEquals(36 * 64, InventoryOps.availableSpace(playerInv, stone));
    }

    private static Inventory fakeInventory(Class<? extends Inventory> iface, int size, int maxStack) {
        @Nullable ItemStack[] slots = new ItemStack[size];
        return (Inventory) Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[]{iface},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getSize" -> size;
                    case "getMaxStackSize" -> maxStack;
                    case "getItem" -> slots[(Integer) args[0]];
                    case "setItem" -> {
                        slots[(Integer) args[0]] = (ItemStack) args[1];
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException("Unexpected call: " + method.getName());
                }
        );
    }

    private static final class FakeStack extends ItemStack {
        private final Material material;
        private int amount;
        private final int maxStackSize;
        private final String tag;

        FakeStack(Material material, int amount, int maxStackSize, String tag) {
            super();
            this.material = material;
            this.amount = amount;
            this.maxStackSize = maxStackSize;
            this.tag = tag;
        }

        @Override public Material getType() { return material; }
        @Override public int getAmount() { return amount; }
        @Override public void setAmount(int amount) { this.amount = amount; }
        @Override public int getMaxStackSize() { return maxStackSize; }
        @Override public boolean isEmpty() { return amount <= 0 || material == Material.AIR; }

        @Override
        public boolean isSimilar(@Nullable ItemStack stack) {
            return stack instanceof FakeStack other
                    && this.material == other.material
                    && this.tag.equals(other.tag);
        }

        @Override
        public ItemStack clone() {
            return new FakeStack(material, amount, maxStackSize, tag);
        }
    }
}
