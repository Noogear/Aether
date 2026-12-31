package com.aether.engine.ui.menu;

import com.aether.engine.internal.ContainerClickRing;
import com.aether.engine.session.SessionRegistry;
import com.aether.engine.ui.menu.MenuLayout.CenterSpacing;
import com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot;
import com.aether.engine.ui.view.core.ViewNavHub;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MenuCoreTest {

    @Test
    void centeredSlotsStayDistinctAndWithinEveryMenu() {
        for (var kind : MenuKind.values()) {
            for (var spacing : CenterSpacing.values()) {
                for (int n = 0; n <= kind.size() + 1; n++) {
                    var slots = MenuLayout.centeredSlots(kind, n, spacing);
                    assertEquals(Math.min(n, kind.size()), slots.length);
                    int last = -1;
                    for (int slot : slots) {
                        assertTrue(slot > last && slot < kind.size());
                        last = slot;
                    }
                }
            }
        }
    }

    @Test
    void centeredSlotsMaintainExactHorizontalAndVerticalSymmetry() {
        // 3x9 BARREL with SPREAD spacing
        assertArrayEquals(new int[]{13}, MenuLayout.centeredSlots(MenuKind.CHEST_3, 1, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{12, 14}, MenuLayout.centeredSlots(MenuKind.CHEST_3, 2, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{11, 13, 15}, MenuLayout.centeredSlots(MenuKind.CHEST_3, 3, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{10, 12, 14, 16}, MenuLayout.centeredSlots(MenuKind.CHEST_3, 4, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{9, 11, 13, 15, 17}, MenuLayout.centeredSlots(MenuKind.CHEST_3, 5, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{2, 4, 6, 20, 22, 24}, MenuLayout.centeredSlots(MenuKind.CHEST_3, 6, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{3, 5, 11, 13, 15, 21, 23}, MenuLayout.centeredSlots(MenuKind.CHEST_3, 7, CenterSpacing.SPREAD));

        // 3x9 BARREL with COMPACT spacing
        assertArrayEquals(new int[]{12, 13, 14}, MenuLayout.centeredSlots(MenuKind.CHEST_3, 3, CenterSpacing.COMPACT));
        assertArrayEquals(new int[]{11, 12, 14, 15}, MenuLayout.centeredSlots(MenuKind.CHEST_3, 4, CenterSpacing.COMPACT));

        // Full mirror symmetry invariant across every count 1..27 on 3x9 and 2,4,6 on 6x9
        for (int n = 1; n <= 27; n++) {
            assertMirrorSymmetric(3, 9, MenuLayout.centeredSlots(MenuKind.CHEST_3, n, CenterSpacing.SPREAD), n);
            assertMirrorSymmetric(3, 9, MenuLayout.centeredSlots(MenuKind.CHEST_3, n, CenterSpacing.COMPACT), n);
        }
        // 6x9 CHEST_6 multi-row symmetry: 6 items spread into symmetric rows [1, 4] x cols [2, 4, 6]
        int[] chest6Six = MenuLayout.centeredSlots(MenuKind.CHEST_6, 6, CenterSpacing.SPREAD);
        assertArrayEquals(new int[]{11, 13, 15, 38, 40, 42}, chest6Six);
        assertMirrorSymmetric(6, 9, chest6Six, 6);
        assertArrayEquals(new int[]{4}, MenuLayout.centeredSlots(MenuKind.GRID_3X3, 1, CenterSpacing.SPREAD));
        assertArrayEquals(new int[]{3, 5}, MenuLayout.centeredSlots(MenuKind.GRID_3X3, 2, CenterSpacing.SPREAD));
    }

    private static void assertMirrorSymmetric(int rows, int cols, int[] slots, int expectedLen) {
        assertEquals(expectedLen, slots.length);
        boolean[] seen = new boolean[rows * cols];
        for (int s : slots) {
            assertTrue(s >= 0 && s < rows * cols, "Slot out of bounds: " + s);
            assertFalse(seen[s], "Duplicate slot: " + s);
            seen[s] = true;
        }
        int maxSlot = rows * cols - 1;
        for (int s : slots) {
            int r = s / cols;
            int c = s % cols;
            assertTrue(seen[r * cols + (cols - 1 - c)],
                    "Horizontal asymmetry for count=" + expectedLen + " slots=" + Arrays.toString(slots));
            assertTrue(seen[maxSlot - s],
                    "Central symmetry mismatch for count=" + expectedLen + " slots=" + Arrays.toString(slots));
        }
    }

    @Test
    void menuLayoutCompilesGridSymbolsAndRejectsMalformedRows() {
        MenuLayout layout = MenuLayout.of(
                "#########",
                "#.......#",
                "#.......#",
                "#<#B#X#>#"
        );
        assertEquals(4, layout.rows());
        assertEquals(36, layout.size());
        assertEquals(14, layout.countOf('.'));
        assertEquals(28, layout.firstSlot('<'));
        assertEquals(30, layout.firstSlot('B'));
        assertEquals(32, layout.firstSlot('X'));
        assertEquals(34, layout.firstSlot('>'));
        assertEquals('#', layout.symbolAt(0));
        char[] syms = layout.symbols();
        java.util.Arrays.sort(syms);
        assertArrayEquals(new char[]{'#', '.', '<', '>', 'B', 'X'}, syms);
        assertArrayEquals(new int[]{10, 11, 12, 13, 14, 15, 16, 19, 20, 21, 22, 23, 24, 25}, layout.slotsOf('.'));

        assertThrows(IllegalArgumentException.class, () -> MenuLayout.of("short"));
        assertThrows(IndexOutOfBoundsException.class, () -> layout.symbolAt(36));
    }

    @Test
    void containerClickRingAndNativeMenuStateEnforce15BitBarriersAndSlotLocks() {
        ContainerClickRing ring = new ContainerClickRing();
        ring.record(7, 10, 0, 12);
        ring.record(7, 11, 1, 13);
        assertEquals(13, ring.consumeStateId(7, 11, 1));
        assertEquals(-1, ring.consumeStateId(7, 11, 1));

        assertTrue(ContainerClickRing.isStale(32767, 0));
        assertTrue(ContainerClickRing.isStale(5, 6));
        assertFalse(ContainerClickRing.isStale(6, 6));
        assertFalse(ContainerClickRing.isStale(1, 32767));

        NativeMenuState state = new NativeMenuState(27, 0L, ring);
        state.markSlotStructureChanged(4);
        state.stampPendingBarriers(20);
        ring.record(1, 4, 0, 19);
        assertEquals(NativeMenuState.ClickDecision.STALE_STRUCTURE, state.evaluateButtonClick(1, 4, 0));
        ring.record(1, 4, 0, 20);
        assertEquals(NativeMenuState.ClickDecision.ALLOW, state.evaluateButtonClick(1, 4, 0));

        assertTrue(state.tryLockSlot(4));
        assertFalse(state.tryLockSlot(4));
        ring.record(1, 4, 0, 21);
        assertEquals(NativeMenuState.ClickDecision.THROTTLED_OR_LOCKED, state.evaluateButtonClick(1, 4, 0));
        state.unlockSlot(4);
        ring.record(1, 4, 0, 22);
        assertEquals(NativeMenuState.ClickDecision.ALLOW, state.evaluateButtonClick(1, 4, 0));
    }

    @Test
    void asyncSlotControllerDiscardsStaleCompletionsViaGenerationToken() {
        StubSession session = new StubSession(27);
        AsyncSlotController ctrl = new AsyncSlotController(session, Runnable::run);
        ItemStack placeholder = new StubItem(Material.CLOCK);
        ItemStack staleResult = new StubItem(Material.COBBLESTONE);
        ItemStack freshResult = new StubItem(Material.DIAMOND);

        CompletableFuture<@Nullable ItemStack> f1 = new CompletableFuture<>();
        CompletableFuture<@Nullable ItemStack> f2 = new CompletableFuture<>();
        ctrl.renderAsync(4, placeholder, f1, null, true);
        assertSame(placeholder, session.items[4]);

        ctrl.renderAsync(4, placeholder, f2, null, true);
        f1.complete(staleResult);
        assertSame(placeholder, session.items[4]);
        f2.complete(freshResult);
        assertSame(freshResult, session.items[4]);
    }

    @Test
    void setAsyncSlotDeliversResolvedItemWhenSessionSetSlotInvalidatesSlot() {
        StubSession session = new StubSession(27);
        AsyncSlotController ctrl = new AsyncSlotController(session, Runnable::run);
        session.controller = ctrl;

        ItemStack placeholder = new StubItem(Material.CLOCK);
        ItemStack freshResult = new StubItem(Material.DIAMOND);
        ItemStack manualOverride = new StubItem(Material.EMERALD);
        ItemStack staleResult = new StubItem(Material.COBBLESTONE);

        CompletableFuture<@Nullable ItemStack> f1 = new CompletableFuture<>();
        session.setAsyncSlot(4, placeholder, f1, null);
        assertSame(placeholder, session.items[4]);
        f1.complete(freshResult);
        assertSame(freshResult, session.items[4]);
        assertEquals(1, session.broadcasts);

        CompletableFuture<@Nullable ItemStack> f2 = new CompletableFuture<>();
        session.setAsyncSlot(5, placeholder, f2, null);
        session.setSlot(5, manualOverride, null);
        f2.complete(staleResult);
        assertSame(manualOverride, session.items[5]);
        assertEquals(1, session.broadcasts);
    }

    @Test
    void viewNavHubTracksCachedDepthCanGoBackAndEpochAcrossStackOps() {
        try (var sessions = SessionRegistry.forStandalone(); var hub = new ViewNavHub(sessions)) {
            UUID player = UUID.randomUUID();
            assertEquals(0, hub.depth(player));
            assertFalse(hub.canGoBack(player));
            assertEquals(0L, hub.epoch(player));

            var f1 = new ViewNavHub.NavFrame(new PrevSnapshot("a", "", 1, Map.of(), Map.of()), () -> {});
            var f2 = new ViewNavHub.NavFrame(new PrevSnapshot("b", "", 1, Map.of(), Map.of()), () -> {});
            hub.push(player, f1);
            assertEquals(1, hub.depth(player));
            assertFalse(hub.canGoBack(player));
            long e1 = hub.epoch(player);
            assertTrue(e1 > 0L);

            hub.push(player, f2);
            assertEquals(2, hub.depth(player));
            assertTrue(hub.canGoBack(player));
            assertTrue(hub.epoch(player) > e1);

            assertTrue(hub.popTop(player, f2));
            assertEquals(1, hub.depth(player));
            assertFalse(hub.canGoBack(player));

            assertTrue(hub.popTop(player, f1));
            assertEquals(0, hub.depth(player));
            assertFalse(hub.canGoBack(player));
            assertEquals(0L, hub.epoch(player));
        }
    }

    private static final class StubSession implements MenuSession {
        final @Nullable ItemStack[] items;
        @Nullable AsyncSlotController controller;
        int broadcasts;
        boolean closed;

        StubSession(int size) { this.items = new ItemStack[size]; }

        @Override public Player viewer() { throw new UnsupportedOperationException(); }
        @Override public int size() { return items.length; }
        @Override public boolean isClosed() { return closed; }
        @Override public void updateSlot(int slot, @Nullable ItemStack item) { items[slot] = item; }
        @Override public void setSlot(int slot, @Nullable ItemStack item, @Nullable Consumer<MenuClick> onClick) {
            if (controller != null) controller.invalidate(slot);
            items[slot] = item;
        }
        @Override public void setAsyncSlot(int slot, @Nullable ItemStack p, CompletableFuture<@Nullable ItemStack> f, @Nullable Consumer<MenuClick> c) {
            if (controller != null) controller.renderAsync(slot, p, f, c, true);
            else items[slot] = p;
        }
        @Override public void invalidateAsyncSlot(int slot) {
            if (controller != null) controller.invalidate(slot);
        }
        @Override public void invalidateAllAsyncSlots() {
            if (controller != null) controller.invalidateAll();
        }
        @Override public void runSlotGuarded(int slot, @Nullable ItemStack o, CompletableFuture<?> t, @Nullable ItemStack r) {}
        @Override public void updateTitle(Component newTitle) {}
        @Override public @Nullable ItemStack stagingItem(int slot) { return null; }
        @Override public List<ItemStack> drainStagingItems() { return List.of(); }
        @Override public void broadcastChanges() { broadcasts++; }
        @Override public void close() { closed = true; }
    }

    private static final class StubItem extends ItemStack {
        private final Material material;
        StubItem(Material material) { super(); this.material = material; }
        @Override public Material getType() { return material; }
        @Override public boolean isEmpty() { return false; }
        @Override public int getAmount() { return 1; }
    }
}
