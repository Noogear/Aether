package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import net.kyori.adventure.key.Key;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Items;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemRarity;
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
        assertEquals(0, InventoryOps.extract(playerInv, any, 10, null));
        assertSame(helmet, playerInv.getItem(39));

        // Storage space only counts slots 0..35 (36 * 64 = 2304)
        ItemStack stone = new FakeStack(Material.STONE, 1, 64, "stone");
        assertEquals(36 * 64, InventoryOps.availableSpace(playerInv, stone));
    }

    @Test
    void inventoryTransferMovesLosslesslyAndYamlItemParserValidatesSpecs() {
        Inventory source = fakeInventory(Inventory.class, 3, 64);
        Inventory target = fakeInventory(Inventory.class, 1, 64);
        ItemStack gold = new FakeStack(Material.GOLD_INGOT, 1, 64, "gold");
        assertEquals(0, InventoryOps.insertAmount(source, gold, 100));

        // Target only holds 64; transferring 80 moves 64 and leaves 36 untouched in source (zero loss)
        int moved = InventoryOps.transfer(source, target, ItemMatcher.material(Material.GOLD_INGOT), 80);
        assertEquals(64, moved);
        assertEquals(64, InventoryOps.countSimilar(target, gold));
        assertEquals(36, InventoryOps.countSimilar(source, gold));
        assertEquals(0, InventoryOps.transfer(source, source, ItemMatcher.any(), 10));

        // CustomBlocks gracefully reports unavailable without server bootstrap
        assertFalse(CustomBlocks.isAvailable());
        assertTrue(CustomBlocks.loadedBlockIds().isEmpty());

        YamlSection valid = YamlLoader.parseString("""
                material: DIAMOND_SWORD
                amount: 1
                name: "<aqua>Aether Blade"
                item-name: "<white>Blade"
                lore:
                  - "<gray>Forged in V3"
                item-model: "aether:blade"
                tooltip-style: "aether:epic"
                rarity: EPIC
                glint: true
                unbreakable: true
                max-stack-size: 1
                color: "#33CCFF"
                custom-model-data:
                  floats: [101.5]
                  flags: [true]
                  strings: ["mythic"]
                enchantments:
                  sharpness: 5
                  "minecraft:unbreaking": 3
                cooldown:
                  seconds: 2.5
                  group: "aether:blade_cd"
                """);
        ItemSpec spec = YamlItemParser.parse(valid);
        assertEquals(Material.DIAMOND_SWORD, spec.material());
        assertEquals(ItemRarity.EPIC, spec.visual().rarity());
        assertEquals(Color.fromRGB(0x33CCFF), spec.visual().dyedColor());
        assertEquals(Key.key("aether", "blade"), spec.visual().itemModel());
        assertEquals(1, spec.visual().customModelData().floats().length);
        assertEquals(101.5F, spec.visual().customModelData().floats()[0], 1e-6F);
        assertEquals(5, spec.mechanics().enchantments().get(Key.key("minecraft", "sharpness")));
        assertEquals(2.5F, spec.mechanics().cooldownSeconds(), 1e-6F);

        ConfigDiagnostics diag = new ConfigDiagnostics();
        assertNull(YamlItemParser.parse(YamlLoader.parseString("""
                material: NOT_REAL_MAT
                amount: 999
                color: "badhex"
                """), diag));
        assertTrue(diag.errorCount() >= 3);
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
