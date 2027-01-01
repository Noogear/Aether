package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.TextParams;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.craftbukkit.inventory.CraftItemStack;
import org.bukkit.entity.Player;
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
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
    void chestProtectionChecksTheExactPartnerOnly() {
        var state = net.minecraft.world.level.block.Blocks.CHEST.defaultBlockState()
                .setValue(net.minecraft.world.level.block.ChestBlock.FACING, net.minecraft.core.Direction.NORTH);
        var property = net.minecraft.world.level.block.ChestBlock.TYPE;
        assertNull(InventoryOps.partnerFace(state));
        assertNull(InventoryOps.partnerFace(net.minecraft.world.level.block.Blocks.BARREL.defaultBlockState()));
        assertEquals(org.bukkit.block.BlockFace.EAST, InventoryOps.partnerFace(
                state.setValue(property, net.minecraft.world.level.block.state.properties.ChestType.LEFT)));
        assertEquals(org.bukkit.block.BlockFace.WEST, InventoryOps.partnerFace(
                state.setValue(property, net.minecraft.world.level.block.state.properties.ChestType.RIGHT)));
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
        ItemSignature sigNamed = ItemSignature.ofNms(namedDiamond, Material.DIAMOND, "craftengine:aether:relic");

        assertEquals(sig1, sig64);
        assertEquals(sig1.hashCode(), sig64.hashCode());
        assertNotEquals(sig1, sigNamed);
        assertTrue(sig1.matchesNms(diamond64));
        assertFalse(sig1.matchesNms(namedDiamond));
        assertEquals("craftengine:aether:relic", sigNamed.customItemId());

        Map<ItemSignature, Long> storage = new HashMap<>();
        storage.put(sig1, 100L);
        storage.merge(sig64, 50L, Long::sum);
        storage.put(sigNamed, 1L);
        assertEquals(150L, storage.get(sig1));
        assertEquals(1L, storage.get(sigNamed));
    }

    @Test
    void wholeOrderCapturesAffectedSlotsAndNeverPartiallyCommits() {
        var chest = fakeInventory(Inventory.class, 54, 64);
        var sample = new FakeStack(Material.DIAMOND, 1, 64, "plain");
        chest.setItem(28, new FakeStack(Material.DIAMOND, 62, 64, "plain"));
        var add = java.util.Objects.requireNonNull(InventoryPlan.exact(chest, sample, 5));
        assertEquals(5, add.delta());
        assertEquals(java.util.List.of(new InventoryPlan.Slot(28, 62, 64), new InventoryPlan.Slot(0, 0, 3)), add.slots());
        chest.setItem(0, new FakeStack(Material.DIAMOND, 3, 64, "named"));
        assertFalse(add.apply(chest, sample));
        assertEquals(62, chest.getItem(28).getAmount());
        chest.setItem(0, null);
        assertTrue(add.apply(chest, sample));
        assertEquals(67, InventoryOps.countSimilar(chest, sample));
        assertTrue(InventoryPlan.exact(chest, sample, -68) == null);
        var take = java.util.Objects.requireNonNull(InventoryPlan.exact(chest, sample, -8));
        assertEquals(-8, take.delta());
        assertTrue(take.apply(chest, sample));
        assertFalse(take.apply(chest, sample));
        assertEquals(59, InventoryOps.countSimilar(chest, sample));
    }

    @Test
    void inventoryOpsHandlesMergingOverflowExtractionAndPlayerStorageBounds() {
        Inventory chest = fakeInventory(Inventory.class, 3, 64);
        ItemStack diamond = new FakeStack(Material.DIAMOND, 1, 64, "plain");
        ItemStack pearl = new FakeStack(Material.ENDER_PEARL, 1, 16, "pearl");

        assertEquals(InventoryOps.ContainerKind.VIRTUAL_OR_UNKNOWN,
                InventoryOps.forEachBlockPosition(chest, (w, x, y, z) -> org.junit.jupiter.api.Assertions.fail()));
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

        // BlockRegistry gracefully degrades without CraftEngine
        try (BlockRegistry blocks = new BlockRegistry()) {
            assertTrue(blocks.knownBlockIds().isEmpty());
        }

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
                skull-texture: "eyJ0ZXh0dXJlcyI6e319"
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
        assertEquals(0x33CCFF, spec.rawComponents().get("minecraft:dyed_color"));
        assertTrue(spec.rawComponents().get("minecraft:enchantments") instanceof Map<?, ?> ench && Integer.valueOf(5).equals(ench.get("minecraft:sharpness")));
        assertTrue(spec.isStaticFastPath());

        var nms = new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND_SWORD), 1, DataComponentPatch.EMPTY);
        NativeItemComponents.applyCompiledPatchNms(nms, spec.compiledPatch());
        assertEquals(Rarity.EPIC, nms.get(DataComponents.RARITY));
        assertEquals(1, nms.get(DataComponents.MAX_STACK_SIZE));
        assertEquals(Boolean.TRUE, nms.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE));
        assertTrue(nms.has(DataComponents.UNBREAKABLE));
        assertEquals(0x33CCFF, nms.get(DataComponents.DYED_COLOR).rgb());
        assertTrue(nms.has(DataComponents.PROFILE));
        assertEquals("aether:blade", String.valueOf(nms.get(DataComponents.ITEM_MODEL)));
        assertEquals("aether:epic", String.valueOf(nms.get(DataComponents.TOOLTIP_STYLE)));
        var cmd = nms.get(DataComponents.CUSTOM_MODEL_DATA);
        assertNotNull(cmd);
        assertEquals(List.of(101.5F), cmd.floats());
        assertEquals(List.of(true), cmd.flags());
        assertEquals(List.of("mythic"), cmd.strings());
        var cooldown = nms.get(DataComponents.USE_COOLDOWN);
        assertNotNull(cooldown);
        assertEquals(2.5F, cooldown.seconds(), 1e-6F);
        assertEquals("aether:blade_cd", cooldown.cooldownGroup().orElseThrow().toString());

        ConfigDiagnostics diag = new ConfigDiagnostics();
        assertNull(YamlItemParser.parse(YamlLoader.parseString("""
                material: NOT_REAL_MAT
                amount: 999
                color: "badhex"
                """), diag));
        assertTrue(diag.errorCount() >= 3);

        // Signed skull shorthand (skull-texture + skull-signature) compiles into ResolvableProfile with signature
        ItemSpec signedSkull = YamlItemParser.parse(YamlLoader.parseString("""
                material: PLAYER_HEAD
                skull-texture: "eyJ0ZXh0dXJlcyI6e319"
                skull-signature: "test-sig-123"
                """));
        var skullNms = new net.minecraft.world.item.ItemStack(Holder.direct(Items.PLAYER_HEAD), 1, DataComponentPatch.EMPTY);
        NativeItemComponents.applyCompiledPatchNms(skullNms, signedSkull.compiledPatch());
        var profile = skullNms.get(DataComponents.PROFILE);
        assertNotNull(profile);
        var texProp = profile.partialProfile().properties().get("textures").iterator().next();
        assertEquals("eyJ0ZXh0dXJlcyI6e319", texProp.value());
        assertEquals("test-sig-123", texProp.signature());

        ConfigDiagnostics sigOnlyDiag = new ConfigDiagnostics();
        assertNull(YamlItemParser.parse(YamlLoader.parseString("""
                material: PLAYER_HEAD
                skull-signature: "orphan-sig"
                """), sigOnlyDiag));
        assertTrue(sigOnlyDiag.hasErrors());
    }

    @Test
    void yamlItemParserSupportsFullMc263ComponentsMergeAndRoundTripExport() {
        YamlSection section = YamlLoader.parseString("""
                material: DIAMOND_SWORD
                max-stack-size: 16
                rarity: EPIC
                item-model: "aether:solar_blade"
                tooltip-style: "aether:mythic"
                unbreakable: true
                glider: {}
                hide-tooltip: true
                attack-range:
                  min_reach: 0.0
                  max_reach: 5.5
                weapon:
                  item_damage_per_attack: 2
                  disable_blocking_for_seconds: 3.0
                food:
                  nutrition: 8
                  saturation: 1.5
                  can_always_eat: true
                consumable:
                  consume_seconds: 1.2
                  animation: "eat"
                equippable:
                  slot: "head"
                  dispensable: true
                use-cooldown:
                  seconds: 4.0
                  cooldown_group: "aether:solar_cd"
                remove-components:
                  - "minecraft:attribute_modifiers"
                components:
                  custom_data:
                    aether_id: "solar_blade"
                    tier: 4
                """);
        ItemSpec spec = YamlItemParser.parse(section);
        assertEquals(List.of("minecraft:attribute_modifiers"), spec.removeComponents());

        // Pre-seed custom_data on the NMS stack to prove merge semantics preserve existing tags
        var existingTag = new CompoundTag();
        existingTag.putString("pre_existing", "keep_me");
        existingTag.putInt("tier", 1);
        var nms = new net.minecraft.world.item.ItemStack(
                Holder.direct(Items.DIAMOND_SWORD), 1,
                DataComponentPatch.builder()
                        .set(DataComponents.CUSTOM_DATA, CustomData.of(existingTag))
                        .set(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY)
                        .build()
        );
        assertTrue(nms.has(DataComponents.ATTRIBUTE_MODIFIERS));

        NativeItemComponents.applyCompiledPatchNms(nms, spec.compiledPatch());

        // Assert every strongly typed MC 26.3 component was applied natively
        assertEquals(16, nms.get(DataComponents.MAX_STACK_SIZE));
        assertEquals(Rarity.EPIC, nms.get(DataComponents.RARITY));
        assertTrue(nms.has(DataComponents.UNBREAKABLE));
        assertTrue(nms.has(DataComponents.GLIDER));
        assertFalse(nms.has(DataComponents.ATTRIBUTE_MODIFIERS));
        assertTrue(spec.compiledPatch().patch().split().removed().contains(DataComponents.ATTRIBUTE_MODIFIERS));
        assertTrue(nms.get(DataComponents.TOOLTIP_DISPLAY).hideTooltip());
        assertEquals(5.5F, nms.get(DataComponents.ATTACK_RANGE).maxReach(), 1e-6F);
        assertEquals(2, nms.get(DataComponents.WEAPON).itemDamagePerAttack());
        assertEquals(3.0F, nms.get(DataComponents.WEAPON).disableBlockingForSeconds(), 1e-6F);
        assertEquals(8, nms.get(DataComponents.FOOD).nutrition());
        assertEquals(1.5F, nms.get(DataComponents.FOOD).saturation(), 1e-6F);
        assertTrue(nms.get(DataComponents.FOOD).canAlwaysEat());
        assertEquals(1.2F, nms.get(DataComponents.CONSUMABLE).consumeSeconds(), 1e-6F);
        assertEquals(EquipmentSlot.HEAD, nms.get(DataComponents.EQUIPPABLE).slot());
        assertEquals(4.0F, nms.get(DataComponents.USE_COOLDOWN).seconds(), 1e-6F);

        // Verify custom_data merge retained 'pre_existing' and updated 'tier' + added 'aether_id'
        var mergedData = nms.get(DataComponents.CUSTOM_DATA);
        assertNotNull(mergedData);
        assertEquals("keep_me", mergedData.copyTag().getString("pre_existing").orElse(null));
        assertEquals("solar_blade", mergedData.copyTag().getString("aether_id").orElse(null));
        assertEquals(4, mergedData.copyTag().getIntOr("tier", -1));

        // Round-trip export -> recompile -> apply to fresh sword -> 100% identical DataComponentPatch
        Map<String, Object> exported = NativeItemComponents.exportComponentsNms(nms);
        assertTrue(exported.containsKey("minecraft:attack_range"));
        assertTrue(exported.containsKey("minecraft:food"));
        assertTrue(exported.containsKey("minecraft:custom_data"));

        // Verify patch export also preserves explicit component removals (!minecraft:...) losslessly
        Map<String, Object> exportedPatch = NativeItemComponents.exportPatch(spec.compiledPatch().patch());
        assertTrue(exportedPatch.containsKey("!minecraft:attribute_modifiers"));
        ConfigDiagnostics patchDiag = new ConfigDiagnostics();
        NativeItemComponents.CompiledPatch reparsedPatch =
                NativeItemComponents.compilePatch(exportedPatch, List.of(), patchDiag, null, null);
        assertFalse(patchDiag.hasErrors(), patchDiag.formatReport());
        assertEquals(spec.compiledPatch().patch(), reparsedPatch.patch());

        ConfigDiagnostics rtDiag = new ConfigDiagnostics();
        NativeItemComponents.CompiledPatch recompiled =
                NativeItemComponents.compilePatch(exported, List.of(), rtDiag, null, null);
        assertFalse(rtDiag.hasErrors(), rtDiag.formatReport());
        assertFalse(rtDiag.hasWarnings(), rtDiag.formatReport());

        var roundTripNms = new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND_SWORD), 1, DataComponentPatch.EMPTY);
        NativeItemComponents.applyCompiledPatchNms(roundTripNms, recompiled);
        assertEquals(nms.getComponentsPatch(), roundTripNms.getComponentsPatch());
        assertTrue(net.minecraft.world.item.ItemStack.isSameItemSameComponents(nms, roundTripNms));
    }

    @Test
    void yamlItemParserHandlesUnitFalseScalarCmdAndReportsPreciseCodecDiagnostics() {
        // Unit false skips component; scalar custom-model-data wraps into floats list; unknown removal only warns
        ConfigDiagnostics okDiag = new ConfigDiagnostics();
        ItemSpec okSpec = YamlItemParser.parse(YamlLoader.parseString("""
                material: STICK
                unbreakable: false
                custom-model-data: 1001
                remove-components:
                  - "minecraft:future_removed_component"
                """), okDiag);
        assertNotNull(okSpec);
        assertFalse(okDiag.hasErrors(), okDiag.formatReport());
        assertEquals(1, okDiag.warningCount());

        var stick = new net.minecraft.world.item.ItemStack(Holder.direct(Items.STICK), 1, DataComponentPatch.EMPTY);
        NativeItemComponents.applyCompiledPatchNms(stick, okSpec.compiledPatch());
        assertFalse(stick.has(DataComponents.UNBREAKABLE));
        assertEquals(List.of(1001.0F), stick.get(DataComponents.CUSTOM_MODEL_DATA).floats());

        // Malformed components: unknown top-level, unknown nested, out-of-range int, invalid enum, bad field type
        ConfigDiagnostics badDiag = new ConfigDiagnostics();
        ItemSpec badSpec = YamlItemParser.parse(YamlLoader.parseString("""
                material: DIAMOND_SWORD
                not_a_real_component: 1
                max-stack-size: 999
                rarity: not_a_rarity
                food:
                  nutrition: "bad"
                components:
                  ghost_component: 42
                """), badDiag);
        assertNull(badSpec);
        assertEquals(5, badDiag.errorCount(), badDiag.formatReport());
        for (ConfigDiagnostics.Entry entry : badDiag.errors()) {
            assertNotNull(entry.span(), "Expected source span on " + entry.format());
            assertTrue(entry.span().line() >= 2, "Expected 1-based line number on " + entry.format());
        }
        String report = badDiag.formatReport();
        assertTrue(report.contains("not_a_real_component"), report);
        assertTrue(report.contains("max-stack-size"), report);
        assertTrue(report.contains("rarity"), report);
        assertTrue(report.contains("food"), report);
        assertTrue(report.contains("components.ghost_component"), report);
    }

    @Test
    void yamlItemParserAutoConsumesReservedKeysChecksCooldownUnknownKeysAndPreservesPrecedence() {
        // 3-layer precedence: top-level component < shorthand < explicit components, plus ignoredKeys + cooldown typo warning
        ConfigDiagnostics diag = new ConfigDiagnostics();
        ItemSpec spec = YamlItemParser.parse(YamlLoader.parseString("""
                material: LEATHER_CHESTPLATE
                slot-id: 9
                dyed-color: 1118481
                color: "#223344"
                components:
                  dyed_color: 1122867
                hide-tooltip: true
                cooldown:
                  seconds: 3.0
                  secons: 1.0
                """), diag, new YamlItemParser.ParseOptions(null, Set.of("slot_id"), false, false));
        assertNotNull(spec, diag::formatReport);
        assertFalse(diag.hasErrors(), diag::formatReport);
        assertEquals(1122867, spec.rawComponents().get("minecraft:dyed_color"));
        assertTrue(spec.rawComponents().containsKey("minecraft:tooltip_display"));
        assertEquals(1, diag.warningCount(), diag::formatReport);
        assertTrue(diag.warnings().getFirst().message().contains("Unknown key 'secons'. Did you mean 'seconds'?"),
                diag.formatReport());

        // Typo on a reserved shorthand property includes typo hint from auto-collected declaredKeys
        ConfigDiagnostics typoDiag = new ConfigDiagnostics();
        assertNull(YamlItemParser.parse(YamlLoader.parseString("""
                material: STICK
                glnt: true
                """), typoDiag));
        assertEquals(1, typoDiag.errorCount(), typoDiag::formatReport);
        assertTrue(typoDiag.errors().getFirst().message().contains("Did you mean 'glint'?"), typoDiag.formatReport());
    }

    @Test
    void itemAndBlockRegistriesRouteProvidersShortCircuitPlainVanillaAndTrackEpochs() {
        AtomicInteger identifyCalls = new AtomicInteger();
        var plainNms = new net.minecraft.world.item.ItemStack(Holder.direct(Items.DIAMOND), 1, DataComponentPatch.EMPTY);
        var customNms = new net.minecraft.world.item.ItemStack(
                Holder.direct(Items.DIAMOND), 1,
                DataComponentPatch.builder().set(DataComponents.CUSTOM_NAME, Component.literal("Fire Egg")).build()
        );
        ItemStack plainMirror = CraftItemStack.asBukkitMirror(plainNms);
        ItemStack customMirror = CraftItemStack.asBukkitMirror(customNms);

        try (ItemRegistry items = new ItemRegistry();
             BlockRegistry blocks = new BlockRegistry();
             ResourceScope scope = new ResourceScope(err -> { throw new AssertionError(err); })) {
            long e0 = items.epoch();
            // ItemRegistry is pure and has no hardcoded external plugin prefixes until hooks register them
            assertFalse(items.hasProviderPrefix("ce:aether:ruby"));

            scope.own(items.registerProvider(new CustomItemProvider() {
                @Override public String namespace() { return "pets"; }
                @Override public List<String> aliases() { return List.of("pet"); }
                @Override public boolean isViewerIndependent() { return true; }
                @Override public @Nullable ItemStack buildItem(String id, @Nullable Player v) {
                    return "fire_dragon".equals(id) ? customMirror : null;
                }
                @Override public @Nullable String identifyItem(ItemStack stack) {
                    identifyCalls.incrementAndGet();
                    return stack == customMirror ? "fire_dragon" : null;
                }
                @Override public Set<String> knownItemIds() { return Set.of("fire_dragon"); }
            }, "AetherPets"));
            assertTrue(items.epoch() > e0);
            assertEquals("pets:fire_dragon", items.normalizeId("pet:fire_dragon"));
            assertTrue(items.isViewerIndependent("pet:fire_dragon"));
            assertSame(customMirror, items.build("pet:fire_dragon", null));
            assertEquals(Set.of("fire_dragon"), items.knownItemIds().get("pets"));

            // Plain vanilla item (empty DataComponentPatch) short-circuits in O(1) without calling provider
            assertNull(items.identify(plainMirror));
            assertFalse(items.matches(plainMirror, "pet:fire_dragon"));
            assertEquals(0, identifyCalls.get());

            // Non-plain custom item routes cleanly through ItemRegistry & ItemMatcher.customItem
            assertEquals("pets:fire_dragon", items.identify(customMirror));
            assertTrue(ItemMatcher.customItem("pet:fire_dragon", items).matches(customMirror));
            assertEquals(2, identifyCalls.get());

            // YamlItemParser is pure & stateless: unified 'item:' key with zero hardcoded plugin aliases
            ItemSpec petSpec = YamlItemParser.parse(YamlLoader.parseString("item: \"pet:fire_dragon\"\n"));
            assertEquals("pet:fire_dragon", petSpec.customItemId());
            assertEquals("pets:fire_dragon", items.normalizeId(petSpec.customItemId()));
            scope.own(items.registerSpec("starter_blade", petSpec, "AetherPets"));
            assertSame(petSpec, items.findSpec("starter_blade"));
            assertTrue(items.isViewerIndependent("spec:starter_blade"));

            // SpecProvider checks nested customItemId viewer-independence and guards against cyclic specs
            scope.own(items.registerProvider(new CustomItemProvider() {
                @Override public String namespace() { return "dyn"; }
                @Override public boolean isViewerIndependent() { return false; }
                @Override public @Nullable ItemStack buildItem(String id, @Nullable Player v) { return customMirror; }
                @Override public @Nullable String identifyItem(ItemStack stack) { return null; }
            }, "DynPlugin"));
            scope.own(items.registerSpec("dyn_wrap", YamlItemParser.parse(YamlLoader.parseString("item: \"dyn:head\"\n")), "DynPlugin"));
            assertFalse(items.isViewerIndependent("spec:dyn_wrap"));
            scope.own(items.registerSpec("cycle_a", YamlItemParser.parse(YamlLoader.parseString("item: \"spec:cycle_a\"\n")), "DynPlugin"));
            assertFalse(items.isViewerIndependent("spec:cycle_a"));

            // ItemSpec.itemParams exposes {item.custom_id} from ItemRegistry and non-scalar name triggers diagnostics
            ItemSpec overlaySpec = YamlItemParser.parse(YamlLoader.parseString("name: \"ID:{item.custom_id}\"\n"),
                    new ConfigDiagnostics(), new YamlItemParser.ParseOptions(null, Set.of(), true, false));
            assertNotNull(overlaySpec);
            TextParams extracted = ItemSpec.itemParams(customMirror, items.identify(customMirror));
            assertEquals("pets:fire_dragon", extracted.string("item.custom_id"));
            assertEquals("DIAMOND", extracted.string("item.material"));
            var resolvedName = overlaySpec.text().resolveName(null, null, extracted);
            assertNotNull(resolvedName);
            assertEquals("ID:pets:fire_dragon", PlainTextComponentSerializer.plainText().serialize(resolvedName));

            ConfigDiagnostics nonScalarDiag = new ConfigDiagnostics();
            assertNull(YamlItemParser.parse(YamlLoader.parseString("material: STICK\nname: [a, b]\n"), nonScalarDiag));
            assertTrue(nonScalarDiag.hasErrors());

            // BlockRegistry custom provider + alias + epoch + ResourceScope cleanup
            Block fakeBlock = (Block) Proxy.newProxyInstance(Block.class.getClassLoader(), new Class<?>[]{Block.class},
                    (p, m, a) -> null);
            long be0 = blocks.epoch();
            scope.own(blocks.registerProvider(new CustomBlockProvider() {
                @Override public String namespace() { return "machines"; }
                @Override public List<String> aliases() { return List.of("m"); }
                @Override public @Nullable String identifyBlock(Block b) { return b == fakeBlock ? "crusher" : null; }
                @Override public boolean place(Location l, String id, Map<String, String> props, CustomBlockProvider.PlaceOptions opts) {
                    return "crusher".equals(id) && opts == CustomBlockProvider.PlaceOptions.DEFAULT;
                }
                @Override public boolean remove(Block b, @Nullable Player p, CustomBlockProvider.RemoveOptions opts) {
                    return b == fakeBlock && opts == CustomBlockProvider.RemoveOptions.PLAYER_BREAK;
                }
                @Override public Set<String> knownBlockIds() { return Set.of("crusher"); }
            }, "AetherMachines"));
            assertTrue(blocks.epoch() > be0);
            assertTrue(blocks.isCustomBlock(fakeBlock));
            assertEquals("machines:crusher", blocks.identify(fakeBlock));
            assertTrue(blocks.matches(fakeBlock, "m:crusher"));
            Location fakeLoc = new Location(null, 0, 64, 0);
            assertTrue(blocks.place(fakeLoc, "m:crusher", Map.of(), CustomBlockProvider.PlaceOptions.DEFAULT));
            assertTrue(blocks.remove(fakeBlock, null, CustomBlockProvider.RemoveOptions.PLAYER_BREAK));
            assertEquals(Set.of("crusher"), blocks.knownBlockIds().get("machines"));
        }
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
