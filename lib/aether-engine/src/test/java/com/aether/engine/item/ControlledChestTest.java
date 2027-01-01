package com.aether.engine.item;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.state.properties.ChestType;
import org.bukkit.craftbukkit.inventory.CraftInventory;
import org.bukkit.craftbukkit.inventory.CraftInventoryCustom;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static com.aether.engine.item.ContainerPolicy.Flow;
import static org.junit.jupiter.api.Assertions.*;

class ControlledChestTest {
    private static ItemStack sample;

    @BeforeAll static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var holder = BuiltInRegistries.ITEM.wrapAsHolder(Items.STONE);
        if (holder instanceof Holder.Reference<Item> stone && !stone.areComponentsBound()) {
            stone.bindComponents(DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build());
        }
        sample = new ItemStack(holder, 1, DataComponentPatch.EMPTY);
        sample.set(DataComponents.CUSTOM_NAME, Component.literal("shop stock"));
    }

    private static ControlledChest chest(ContainerPolicy policy, int x) {
        return new ControlledChest(BlockEntityTypes.CHEST, new BlockPos(x, 65, 0), Blocks.CHEST.defaultBlockState(), policy);
    }

    @Test void nativeHopperSplitsAcrossHalvesWithoutExposingStockToPull() {
        for (boolean paired : new boolean[]{false, true}) {
            var policy = new ContainerPolicy(Flow.INPUT);
            var a = chest(policy, 0);
            var b = chest(policy, 1);
            Container target = paired ? new CompoundContainer(a, b) : a;
            Container stock = paired ? new CompoundContainer(a.stock, b.stock) : a.stock;
            for (var direction : Direction.values()) checkPush(target, stock, direction);
            var registry = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
            var last = paired ? b : a;
            var saved = last.saveWithoutMetadata(registry);
            var loaded = BlockEntityTypes.CHEST.create(last.getBlockPos(), last.getBlockState());
            loaded.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, registry, saved));
            assertEquals(64, loaded.getItem(26).getCount());
            assertTrue(ItemStack.isSameItemSameComponents(sample, loaded.getItem(26)));
        }
    }

    private static void checkPush(Container target, Container stock, Direction side) {
        var source = new SimpleContainer(5);
        stock.clearContent();
        assertTrue(HopperBlockEntity.addItem(source, target, sample.copyWithCount(24), side).isEmpty());
        assertTrue(HopperBlockEntity.addItem(source, target, sample.copyWithCount(20), side).isEmpty());
        assertEquals(44, stock.getItem(0).getCount());
        var other = sample.copy();
        other.remove(DataComponents.CUSTOM_NAME);
        assertTrue(HopperBlockEntity.addItem(source, target, other, side).isEmpty());
        assertEquals(44, stock.getItem(0).getCount());
        assertEquals(1, stock.getItem(1).getCount());
        int last = stock.getContainerSize() - 1;
        for (int i = 0; i <= last; i++) stock.setItem(i, sample.copyWithCount(64));
        stock.setItem(0, sample.copyWithCount(62));
        stock.setItem(last, sample.copyWithCount(63));
        var hopper = new HopperBlockEntity(BlockPos.ZERO, Blocks.HOPPER.defaultBlockState());
        hopper.setItem(0, sample.copyWithCount(9));
        var rest = HopperBlockEntity.addItem(hopper, target, hopper.getItem(0), side);
        assertSame(hopper.getItem(0), rest);
        assertEquals(6, hopper.getItem(0).getCount());
        assertEquals(6, rest.getCount());
        assertTrue(ItemStack.isSameItemSameComponents(sample, rest));
        assertEquals(6, HopperBlockEntity.addItem(source, target, rest, side).getCount());
        for (int i = 0; i <= last; i++) {
            assertEquals(64, stock.getItem(i).getCount());
            assertTrue(target.getItem(i).isEmpty());
        }
        assertEquals(stock.getMaxStackSize(), target.getMaxStackSize());
    }

    @Test void partialBatchRespectsItemComponentsAndTheSmallerNativeLimit() {
        var policy = new ContainerPolicy(Flow.INPUT);
        var a = chest(policy, 0);
        var source = new HopperBlockEntity(BlockPos.ZERO, Blocks.HOPPER.defaultBlockState());
        var small = sample.copy();
        small.set(DataComponents.MAX_STACK_SIZE, 16);
        for (int i = 0; i < 27; i++) a.stock.setItem(i, sample.copyWithCount(48));
        a.stock.setItem(15, small.copyWithCount(15));
        source.setItem(0, small.copyWithCount(4));
        var rest = HopperBlockEntity.addItem(source, a, source.getItem(0), Direction.NORTH);
        assertEquals(3, rest.getCount());
        assertEquals(16, a.stock.getItem(15).getCount());
        assertEquals(48, a.stock.getItem(0).getCount());
        a.stock.setMaxStackSize(12);
        a.stock.setItem(15, small.copyWithCount(10));
        assertEquals(1, HopperBlockEntity.addItem(source, a, rest, Direction.NORTH).getCount());
        assertEquals(12, a.stock.getItem(15).getCount());
        assertEquals(12, a.getMaxStackSize());
        assertEquals(1, source.getItem(0).getCount());
        assertTrue(a.removeItem(15, 8).isEmpty());
        assertEquals(12, a.stock.getItem(15).getCount());
    }

    @Test void onlyTheAuthorizedPartnerCanCommitAnExpansion() {
        var origin = chest(new ContainerPolicy(Flow.INPUT), 0);
        var paired = origin.getBlockState().setValue(net.minecraft.world.level.block.ChestBlock.TYPE,
                net.minecraft.world.level.block.state.properties.ChestType.LEFT);
        var neighbor = origin.getBlockPos().relative(net.minecraft.world.level.block.ChestBlock.getConnectedDirection(paired));
        var count = new java.util.concurrent.atomic.AtomicInteger();
        origin.whenJoined(neighbor.above(), count::incrementAndGet);
        origin.setBlockState(paired);
        assertEquals(0, count.get());
        origin.setBlockState(Blocks.CHEST.defaultBlockState());
        origin.whenJoined(neighbor, count::incrementAndGet);
        assertEquals(0, count.get());
        origin.setBlockState(paired);
        origin.setBlockState(paired);
        assertEquals(1, count.get());
    }

    @Test void replacementPreservesVanillaIdsAndNativePayload() {
        var registry = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var policy = new ContainerPolicy(Flow.INPUT);
        for (var type : java.util.List.of(BlockEntityTypes.CHEST, BlockEntityTypes.TRAPPED_CHEST,
                BlockEntityTypes.BARREL, BlockEntityTypes.SHULKER_BOX)) {
            var state = type == BlockEntityTypes.CHEST ? Blocks.CHEST.defaultBlockState()
                    : type == BlockEntityTypes.TRAPPED_CHEST ? Blocks.TRAPPED_CHEST.defaultBlockState()
                    : type == BlockEntityTypes.BARREL ? Blocks.BARREL.defaultBlockState() : Blocks.SHULKER_BOX.defaultBlockState();
            var raw = (net.minecraft.world.level.block.entity.BaseContainerBlockEntity) type.create(BlockPos.ZERO, state);
            raw.setItem(19, sample.copyWithCount(41));
            raw.name = Component.literal("stock");
            var installed = NativeContainers.controlled(raw, policy);
            NativeContainers.copy(raw, installed, registry);
            assertSame(raw.getType(), installed.getType());
            assertFalse(installed.canTakeItem(new SimpleContainer(5), 19, sample));
            var stock = NativeContainers.nativeStock(installed, policy);
            assertEquals(41, stock.getItem(19).getCount());
            stock.setItem(19, sample.copyWithCount(27));
            NativeContainers.copy(installed, raw, registry);
            assertEquals(27, raw.getItem(19).getCount());
            assertEquals("stock", raw.getCustomName().getString());
            policy.update(Flow.OUTPUT);
            assertTrue(installed.canTakeItem(new SimpleContainer(5), 19, sample));
            assertFalse(installed.canPlaceItem(19, sample));
            policy.update(Flow.INPUT);
        }
    }

    @Test void stockUsesNativeOrderAndRejectsMixedBindings() {
        var policy = new ContainerPolicy(Flow.INPUT);
        var a = chest(policy, 1);
        var b = chest(new ContainerPolicy(Flow.INPUT), 0);
        var pair = new CompoundContainer(a, b);
        assertThrows(IllegalStateException.class, () -> NativeContainers.nativeStock(pair, policy));
        b.bind(policy);
        var stock = NativeContainers.nativeStock(pair, policy);
        stock.setItem(0, sample.copyWithCount(42));
        stock.setItem(53, sample.copyWithCount(32));
        assertEquals(42, a.getContents().get(0).getCount());
        assertEquals(32, b.getContents().get(26).getCount());
        stock.clearContent();
        assertTrue(a.stock.isEmpty());
        assertTrue(b.stock.isEmpty());
    }

    private static Container provided(ChestType type, ContainerPolicy policy, Container source, int x) {
        var state = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.TYPE, type);
        var raw = BlockEntityTypes.CHEST.create(new BlockPos(x, 65, 0), state);
        return SuppliedContainer.attach(raw, policy, source,
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
    }

    @Test void providedInventorySharesTrustedViewAndHoppersButNeverPersistsInChunk() {
        var policy = new ContainerPolicy(Flow.INPUT);
        var registry = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var external = new CraftInventoryCustom(null, 54);
        var source = ProviderSlots.resolve(external);
        var first = provided(ChestType.RIGHT, policy, source, 17);
        var second = provided(ChestType.LEFT, policy, source, 16);
        var pair = new CompoundContainer(first, second);
        var stock = NativeContainers.nativeStock(pair, policy);
        assertEquals(54, pair.getContainerSize());
        assertEquals(54, stock.getContainerSize());
        assertTrue(NativeContainers.trustedView(new CraftInventory(stock)));
        assertFalse(NativeContainers.trustedView(new CraftInventory(pair)));
        for (var side : Direction.values()) checkPush(pair, stock, side);
        assertEquals(64, source.getItem(53).getCount());
        policy.update(Flow.OUTPUT);
        assertEquals(5, pair.removeItem(53, 5).getCount());
        assertEquals(59, source.getItem(53).getCount());
        assertSame(source.getItem(53), stock.getItem(53));
        policy.update(Flow.CLOSED);
        stock.setItem(0, sample.copyWithCount(7));
        assertEquals(7, source.getItem(0).getCount());
        assertTrue(pair.getItem(0).isEmpty());
        for (var part : java.util.List.of(first, second)) {
            var raw = BlockEntityTypes.CHEST.create(BlockPos.ZERO, Blocks.CHEST.defaultBlockState());
            NativeContainers.copy((BaseContainerBlockEntity) part, raw, registry);
            assertTrue(raw.isEmpty());
            assertEquals(27, raw.getContainerSize());
        }
        assertEquals(59, source.getItem(53).getCount());
        assertEquals(7, source.getItem(0).getCount());
    }

    @Test void customSingleAndExpansionPartitionTheSameBackingExactlyOnce() {
        var policy = new ContainerPolicy(Flow.BOTH);
        var source = new SimpleContainer(45);
        var single = (ControlledChest) provided(ChestType.SINGLE, policy, source, 0);
        assertEquals(45, single.getSlotsForFace(Direction.UP).length);
        source.setItem(44, sample.copyWithCount(18));
        assertSame(source.getItem(44), single.getItem(44));
        single.setBlockState(single.getBlockState().setValue(ChestBlock.TYPE, ChestType.LEFT));
        var first = provided(ChestType.RIGHT, policy, source, 1);
        var pair = new CompoundContainer(first, single);
        assertEquals(45, pair.getContainerSize());
        assertEquals(18, NativeContainers.nativeStock(pair, policy).getItem(44).getCount());
        var unrelated = provided(ChestType.RIGHT, policy, new SimpleContainer(45), 1);
        SuppliedContainer.requireSource(first, source);
        assertThrows(IllegalStateException.class, () -> SuppliedContainer.requireSource(unrelated, source));
        assertThrows(IllegalStateException.class, () -> SuppliedContainer.requireSource(chest(policy, 1), source));
    }

    @Test void providerRejectsNonemptyPhysicalStockAndCannotAliasAnotherPhysicalBlock() {
        var registry = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var raw = BlockEntityTypes.CHEST.create(BlockPos.ZERO, Blocks.CHEST.defaultBlockState());
        raw.setItem(25, sample.copyWithCount(37));
        var source = new SimpleContainer(27);
        assertThrows(IllegalStateException.class, () -> SuppliedContainer.attach(raw, new ContainerPolicy(Flow.BOTH), source, registry));
        assertThrows(IllegalArgumentException.class, () -> ProviderSlots.resolve(new CraftInventory(raw)));
        assertEquals(37, raw.getItem(25).getCount());
        assertTrue(source.isEmpty());
    }

    @Test void customBarrelAndShulkerUseExternalSlotsWhileVanillaSaveStaysEmpty() {
        var registry = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        for (var raw : java.util.List.<BaseContainerBlockEntity>of(
                BlockEntityTypes.BARREL.create(BlockPos.ZERO, Blocks.BARREL.defaultBlockState()),
                BlockEntityTypes.SHULKER_BOX.create(BlockPos.ZERO, Blocks.SHULKER_BOX.defaultBlockState()))) {
            var policy = new ContainerPolicy(Flow.INPUT);
            var external = new SimpleContainer(27);
            var port = SuppliedContainer.attach(raw, policy, external, registry);
            assertTrue(HopperBlockEntity.addItem(new SimpleContainer(5), port, sample.copyWithCount(12), Direction.DOWN).isEmpty());
            assertEquals(12, external.getItem(0).getCount());
            assertFalse(port.canTakeItem(new SimpleContainer(5), 0, sample));
            policy.update(Flow.OUTPUT);
            assertEquals(6, port.removeItem(0, 6).getCount());
            NativeContainers.copy(port, raw, registry);
            assertTrue(raw.isEmpty());
            assertEquals(6, external.getItem(0).getCount());
        }
    }

    @Test void nativeMenuReadsAndWritesTrustedSlotsRegardlessOfAutomation() {
        var policy = new ContainerPolicy(Flow.CLOSED);
        var first = chest(policy, 0);
        var second = chest(policy, 1);
        var inventory = new CompoundContainer(first, second);
        var stock = NativeContainers.nativeStock(inventory, policy);
        assertSame(net.minecraft.world.inventory.MenuType.GENERIC_9x3, ContainerMenus.menuType(first.getContainerSize()));
        assertSame(net.minecraft.world.inventory.MenuType.GENERIC_9x6, ContainerMenus.menuType(stock.getContainerSize()));
        assertThrows(IllegalArgumentException.class, () -> ContainerMenus.menuType(81));
        for (Flow flow : Flow.values()) {
            policy.update(flow);
            stock.setItem(39, sample.copyWithCount(12));
            assertEquals(12, second.getContents().get(12).getCount());
            assertEquals(3, stock.removeItem(39, 3).getCount());
            assertEquals(9, stock.getItem(39).getCount());
            assertEquals(flow.supplies, !inventory.getItem(39).isEmpty());
            assertEquals(flow.accepts, inventory.canPlaceItem(39, sample));
            stock.clearContent();
        }
    }

    @Test void independentAutomationPermissionsApplyToBothHalves() {
        var policy = new ContainerPolicy(Flow.CLOSED);
        var a = chest(policy, 0);
        var b = chest(policy, 1);
        var pair = new CompoundContainer(a, b);
        var source = new SimpleContainer(5);
        b.stock.setItem(26, sample.copyWithCount(7));
        assertTrue(pair.getItem(53).isEmpty());
        for (Flow flow : Flow.values()) {
            policy.update(flow);
            assertEquals(flow.supplies, a.canTakeItem(source, 0, sample));
            assertEquals(flow.supplies, !pair.getItem(53).isEmpty());
            assertEquals(flow.accepts, HopperBlockEntity.addItem(source, pair, sample.copy(), Direction.UP).isEmpty());
        }
        assertEquals(2, a.stock.getItem(0).getCount());
        assertEquals(7, pair.removeItem(53, 7).getCount());
        assertTrue(b.stock.isEmpty());
    }

    @Test void trustedShulkerStockRejectsNestedBoxesEvenWithAutomationClosed() {
        var policy = new ContainerPolicy(Flow.CLOSED);
        var box = new NativeContainers.Shulker(BlockPos.ZERO, Blocks.SHULKER_BOX.defaultBlockState(), policy);
        var stock = box.stock();
        var holder = BuiltInRegistries.ITEM.wrapAsHolder(Items.SHULKER_BOX);
        if (holder instanceof Holder.Reference<Item> ref && !ref.areComponentsBound()) {
            ref.bindComponents(DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 1).build());
        }
        var nested = new ItemStack(holder, 1, DataComponentPatch.EMPTY);
        assertTrue(stock.canPlaceItem(0, sample));
        assertFalse(stock.canPlaceItem(0, nested));
        assertThrows(IllegalArgumentException.class, () -> stock.setItem(0, nested));
        var inventory = new CraftInventory(stock);
        var sampleBox = org.bukkit.craftbukkit.inventory.CraftItemStack.asBukkitMirror(nested);
        assertEquals(0, InventoryOps.availableSpace(inventory, sampleBox));
        assertEquals(1, InventoryOps.insertAmount(inventory, sampleBox, 1));
        assertNull(InventoryPlan.exact(inventory, sampleBox, 1));
        var forged = new InventoryPlan(java.util.List.of(new InventoryPlan.Slot(0, 0, 1)));
        assertFalse(forged.apply(inventory, sampleBox));
        assertTrue(stock.isEmpty());
        policy.update(Flow.INPUT);
        assertFalse(box.canPlaceItemThroughFace(0, nested, Direction.DOWN));
    }
}
