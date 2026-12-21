package com.aether.engine.ui.inventory;

import com.aether.core.kernel.ResourceScope.Registration;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SharedVirtualInventoryTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void sharedVirtualInventoryHandlesAtomicClicksCasUpdatesViewerLifecycleAndFreeze() {
        var inv = new SharedVirtualInventory(9, 64, null);
        DataComponentPatch stack64 = DataComponentPatch.builder().set(DataComponents.MAX_STACK_SIZE, 64).build();
        var diamond = new ItemStack(Holder.direct(Items.DIAMOND), 1, stack64);
        var emerald = new ItemStack(Holder.direct(Items.EMERALD), 1, stack64);

        assertEquals(0, inv.insertNmsForTest(diamond, 10));
        assertEquals(10, inv.getNmsForTest(0).getCount());

        // Right-click with empty cursor splits half (ceil(10/2)=5)
        var slots = new ItemStack[]{inv.getNmsForTest(0)};
        var split = SharedInventoryClickOps.applyClick(
                slots, 0, ItemStack.EMPTY, SharedVirtualInventory.SlotClickKind.RIGHT, 64, null
        );
        assertTrue(split.changed());
        assertEquals(5, split.newCarried().getCount());
        assertEquals(5, split.newSlotItem().getCount());

        // Drop-one reduces stack by 1 and yields dropped stack of size 1
        var dropOne = SharedInventoryClickOps.applyClick(
                slots, 0, ItemStack.EMPTY, SharedVirtualInventory.SlotClickKind.DROP_ONE, 64, null
        );
        assertTrue(dropOne.changed());
        assertEquals(4, dropOne.newSlotItem().getCount());
        assertEquals(1, dropOne.droppedItem().getCount());

        // CAS replace succeeds on exact match and fails on mismatch
        assertTrue(inv.replaceNmsForTest(0, diamond.copyWithCount(10), emerald.copyWithCount(3)));
        assertFalse(inv.replaceNmsForTest(0, diamond.copyWithCount(10), diamond.copyWithCount(1)));
        assertEquals(3, inv.getNmsForTest(0).getCount());

        // Decoupled VirtualInventoryViewer registration, detach, and freeze broadcast
        AtomicInteger frozenCount = new AtomicInteger();
        AtomicBoolean activeFlag = new AtomicBoolean(true);
        VirtualInventoryViewer viewerA = new VirtualInventoryViewer() {
            @Override public void onSlotChanged(int virtualSlot, org.bukkit.inventory.@Nullable ItemStack newItem, long revision) {}
            @Override public void onInventoryFrozen() { frozenCount.incrementAndGet(); }
            @Override public boolean isActive() { return activeFlag.get(); }
        };
        VirtualInventoryViewer viewerB = new VirtualInventoryViewer() {
            @Override public void onSlotChanged(int virtualSlot, org.bukkit.inventory.@Nullable ItemStack newItem, long revision) {}
            @Override public void onInventoryFrozen() { frozenCount.incrementAndGet(); }
        };
        Registration regA = inv.addViewer(viewerA);
        Registration regB = inv.addViewer(viewerB);
        assertEquals(2, inv.viewerCount());
        regA.close();
        assertEquals(1, inv.viewerCount());

        try (SharedInventoryPool<String> pool = new SharedInventoryPool<>()) {
            SharedVirtualInventory pooled = pool.getOrCreate("chest:1", ignored -> inv);
            assertSame(inv, pooled);
            assertTrue(pool.invalidateAndFreeze("chest:1"));
            assertTrue(inv.isFrozen());
            assertEquals(1, frozenCount.get());
            assertEquals(0, inv.viewerCount());
            assertNull(pool.find("chest:1"));
            assertEquals(5, inv.insertNmsForTest(diamond, 5));

            // Attaching a late viewer to an already-frozen inventory immediately triggers freeze callback
            inv.addViewer(viewerB);
            assertEquals(2, frozenCount.get());
            regB.close();
        }

        // Large virtual vault (>54 slots) and bounded slice insertion never spill across pages
        var vault = new SharedVirtualInventory(120, 64, null);
        assertEquals(0, vault.insertNmsSliceForTest(54, 2, diamond, 128));
        assertTrue(vault.getNmsForTest(53).isEmpty());
        assertEquals(64, vault.getNmsForTest(54).getCount());
        assertEquals(64, vault.getNmsForTest(55).getCount());
        assertTrue(vault.getNmsForTest(56).isEmpty());
        assertEquals(10, vault.insertNmsSliceForTest(54, 2, diamond, 10));
    }
}
