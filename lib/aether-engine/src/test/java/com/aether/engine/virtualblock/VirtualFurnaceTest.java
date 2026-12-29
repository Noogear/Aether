package com.aether.engine.virtualblock;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link VirtualFurnace} bounded event-jump smelting, lava bucket fuel remainder,
 * mid-craft cooling, binary header persistence, and detached {@link VirtualFurnaceContainer} safety.
 */
final class VirtualFurnaceTest {

    private static DataComponentPatch stack64;

    private static final VirtualFurnaceEngine.SmeltRules STANDARD_RULES = new VirtualFurnaceEngine.SmeltRules() {
        @Override
        public VirtualFurnaceEngine.@Nullable RecipeSpec findRecipe(ItemStack input) {
            if (input.is(Items.RAW_IRON)) {
                return new VirtualFurnaceEngine.RecipeSpec(stack(Items.IRON_INGOT, 1), 200, 0.7F);
            }
            return null;
        }

        @Override
        public int burnDuration(ItemStack fuel) {
            if (fuel.is(Items.COAL)) return 1600;
            if (fuel.is(Items.LAVA_BUCKET)) return 20000;
            if (fuel.is(Items.STICK)) return 100;
            return 0;
        }

        @Override
        public float speedMultiplier(ItemStack fuel) {
            return 1.0F;
        }

        @Override
        public ItemStack fuelRemainder(ItemStack fuel) {
            return fuel.is(Items.LAVA_BUCKET) ? stack(Items.BUCKET, 1) : ItemStack.EMPTY;
        }
    };

    private static final VirtualFurnaceEngine.SmeltRules BLAST_RULES = new VirtualFurnaceEngine.SmeltRules() {
        @Override
        public VirtualFurnaceEngine.@Nullable RecipeSpec findRecipe(ItemStack input) {
            if (input.is(Items.RAW_IRON)) {
                return new VirtualFurnaceEngine.RecipeSpec(stack(Items.IRON_INGOT, 1), 100, 0.7F);
            }
            return null;
        }

        @Override
        public int burnDuration(ItemStack fuel) {
            return fuel.is(Items.COAL) ? 800 : 0;
        }

        @Override
        public float speedMultiplier(ItemStack fuel) {
            return 1.0F;
        }

        @Override
        public ItemStack fuelRemainder(ItemStack fuel) {
            return ItemStack.EMPTY;
        }
    };

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        stack64 = DataComponentPatch.builder().set(DataComponents.MAX_STACK_SIZE, 64).build();
    }

    private static ItemStack stack(Item item, int count) {
        return new ItemStack(Holder.direct(item), count, stack64);
    }

    @Test
    void eventJumpSmeltsFullStackAndBurnsOutFuelOverLongOfflineWindow() {
        VirtualFurnace furnace = VirtualFurnace.create(VirtualFurnaceKind.FURNACE);
        furnace.slots.set(VirtualFurnace.SLOT_INPUT, stack(Items.RAW_IRON, 16));
        furnace.slots.set(VirtualFurnace.SLOT_FUEL, stack(Items.COAL, 2));

        assertTrue(furnace.advanceForTest(100_000L, STANDARD_RULES));
        assertTrue(furnace.slots.get(VirtualFurnace.SLOT_INPUT).isEmpty());
        assertTrue(furnace.slots.get(VirtualFurnace.SLOT_FUEL).isEmpty());
        assertEquals(Items.IRON_INGOT, furnace.slots.get(VirtualFurnace.SLOT_RESULT).getItem());
        assertEquals(16, furnace.slots.get(VirtualFurnace.SLOT_RESULT).getCount());
        assertEquals(11.2F, furnace.storedExperience, 0.001F);
        assertEquals(0, furnace.litTimeRemaining);
        assertEquals(0, furnace.cookingTimer);
        assertFalse(furnace.isLit());
    }

    @Test
    void lavaBucketFuelLeavesEmptyBucketRemainder() {
        VirtualFurnace furnace = VirtualFurnace.create(VirtualFurnaceKind.FURNACE);
        furnace.slots.set(VirtualFurnace.SLOT_INPUT, stack(Items.RAW_IRON, 2));
        furnace.slots.set(VirtualFurnace.SLOT_FUEL, stack(Items.LAVA_BUCKET, 1));

        assertTrue(furnace.advanceForTest(400L, STANDARD_RULES));
        assertTrue(furnace.slots.get(VirtualFurnace.SLOT_INPUT).isEmpty());
        assertEquals(Items.BUCKET, furnace.slots.get(VirtualFurnace.SLOT_FUEL).getItem());
        assertEquals(1, furnace.slots.get(VirtualFurnace.SLOT_FUEL).getCount());
        assertEquals(Items.IRON_INGOT, furnace.slots.get(VirtualFurnace.SLOT_RESULT).getItem());
        assertEquals(2, furnace.slots.get(VirtualFurnace.SLOT_RESULT).getCount());
        assertEquals(19600, furnace.litTimeRemaining);
        assertTrue(furnace.isLit());
    }

    @Test
    void midCraftPartialProgressCoolsDownWhenFuelExhausts() {
        VirtualFurnace furnace = VirtualFurnace.create(VirtualFurnaceKind.FURNACE);
        furnace.slots.set(VirtualFurnace.SLOT_INPUT, stack(Items.RAW_IRON, 4));
        furnace.slots.set(VirtualFurnace.SLOT_FUEL, stack(Items.STICK, 1));

        assertTrue(furnace.advanceForTest(100L, STANDARD_RULES));
        assertEquals(100, furnace.cookingTimer);
        assertEquals(0, furnace.litTimeRemaining);
        assertFalse(furnace.isLit());
        assertTrue(furnace.slots.get(VirtualFurnace.SLOT_RESULT).isEmpty());

        assertTrue(furnace.advanceForTest(25L, STANDARD_RULES));
        assertEquals(50, furnace.cookingTimer);

        assertTrue(furnace.advanceForTest(100L, STANDARD_RULES));
        assertEquals(0, furnace.cookingTimer);
        assertFalse(furnace.advanceForTest(50L, STANDARD_RULES));
    }

    @Test
    void blastFurnaceMidCraftAndBinaryHeaderRoundTripPreserveState() {
        VirtualFurnace furnace = VirtualFurnace.create(VirtualFurnaceKind.BLAST_FURNACE);
        furnace.lastGameTime = 123456L;
        furnace.slots.set(VirtualFurnace.SLOT_INPUT, stack(Items.RAW_IRON, 3));
        furnace.slots.set(VirtualFurnace.SLOT_FUEL, stack(Items.COAL, 1));

        assertTrue(furnace.advanceForTest(250L, BLAST_RULES));
        assertEquals(1, furnace.slots.get(VirtualFurnace.SLOT_INPUT).getCount());
        assertEquals(2, furnace.slots.get(VirtualFurnace.SLOT_RESULT).getCount());
        assertEquals(50, furnace.cookingTimer);
        assertEquals(550, furnace.litTimeRemaining);
        assertTrue(furnace.isLit());

        byte[] encoded = VirtualFurnaceCodec.encodeParts(
                VirtualFurnaceCodec.captureState(furnace), new byte[]{1, 2, 3}
        );
        VirtualFurnaceCodec.StateSnapshot decoded = VirtualFurnaceCodec.decodeHeaderOnly(encoded);
        VirtualFurnace restored = VirtualFurnace.create(VirtualFurnaceKind.BLAST_FURNACE);
        VirtualFurnaceCodec.restoreStateOnly(restored, decoded);

        assertEquals(550, restored.litTimeRemaining);
        assertEquals(800, restored.litTotalTime);
        assertEquals(50, restored.cookingTimer);
        assertEquals(100, restored.cookingTotalTime);
        assertEquals(1.4F, restored.storedExperience, 0.001F);
        assertEquals(123456L, restored.lastGameTime);
        assertTrue(restored.isLit());
    }

    @Test
    void detachedContainerBridgeAndFreezeSemanticsProtectAgainstMutations() {
        VirtualFurnace furnace = VirtualFurnace.create(VirtualFurnaceKind.SMOKER);
        furnace.slots.set(VirtualFurnace.SLOT_INPUT, stack(Items.RAW_IRON, 1));
        furnace.slots.set(VirtualFurnace.SLOT_FUEL, stack(Items.COAL, 1));
        furnace.advanceForTest(50L, STANDARD_RULES);

        VirtualFurnaceContainer container = new VirtualFurnaceContainer(furnace, new BlockPos(8, 80, 8));
        assertInstanceOf(AbstractFurnaceBlockEntity.class, container);
        assertNull(container.getOwner());
        assertNull(container.getOwner(false));
        assertNull(container.getLocation());
        assertEquals(3, container.getContainerSize());

        var data = VirtualFurnaceContainer.containerData(furnace);
        assertEquals(4, data.getCount());
        assertEquals(1550, data.get(0));
        assertEquals(1600, data.get(1));
        assertEquals(50, data.get(2));
        assertEquals(200, data.get(3));

        furnace.invalidateAndFreeze();
        assertTrue(furnace.isFrozen());
        assertFalse(furnace.isLit());
        assertFalse(container.stillValid(null));
        assertFalse(furnace.advanceForTest(500L, STANDARD_RULES));
        container.setItem(VirtualFurnace.SLOT_RESULT, stack(Items.DIAMOND, 1));
        assertTrue(furnace.slots.get(VirtualFurnace.SLOT_RESULT).isEmpty());
    }

    @Test
    void workstationAndFurnaceKindsExposeExpectedValues() {
        assertEquals(4, VirtualWorkstationKind.values().length);
        assertEquals(200, VirtualFurnaceKind.FURNACE.defaultCookTicks());
        assertEquals(100, VirtualFurnaceKind.BLAST_FURNACE.defaultCookTicks());
        assertEquals(100, VirtualFurnaceKind.SMOKER.defaultCookTicks());
    }
}
