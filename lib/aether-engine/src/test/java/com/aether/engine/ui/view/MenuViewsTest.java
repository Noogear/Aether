package com.aether.engine.ui.view;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuKind;
import com.aether.engine.ui.menu.MenuLayout;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MenuViewsTest {

    @Test
    void paginatedMenuSupportsSyncAsyncPrefetchCustomSymbolsFilteringAndClamping() {
        MenuLayout layout = MenuLayout.of("BBBBBBBBB", "BIIIBIIIB", "BPBBBBBNB");
        List<String> backing = new ArrayList<>(List.of("apple", "apricot", "banana", "berry", "cherry", "citrus", "date", "fig"));
        ItemStack prevIcon = new StubItem(Material.ARROW, "prev");
        ItemStack nextIcon = new StubItem(Material.SPECTRAL_ARROW, "next");
        ItemStack disabledIcon = new StubItem(Material.GRAY_STAINED_GLASS_PANE, "off");
        ItemStack emptyIcon = new StubItem(Material.BARRIER, "empty");

        FakeSession session = new FakeSession(layout.size());
        PaginatedMenu<String> menu = PaginatedMenu.<String>builder(layout, new PaginatedMenu.PagedSymbols('I', 'P', 'N', 'B'))
                .title((p, total) -> Component.text("Shop " + p + "/" + total))
                .items(() -> backing)
                .renderer((name, idx) -> new StubItem(Material.PAPER, name + ":" + idx))
                .onItemClick((name, pagerSession, click) -> {})
                .navigationButtons(prevIcon, nextIcon, disabledIcon)
                .emptyItem(emptyIcon);

        PaginatedSession<String> pager = menu.openWithSession(session);
        assertEquals(2, pager.totalPages());
        assertSame(disabledIcon, session.items[layout.firstSlot('P')]);
        assertSame(nextIcon, session.items[layout.firstSlot('N')]);
        assertEquals("apple:0", ((StubItem) session.items[10]).label);

        assertTrue(pager.nextPage());
        assertEquals(List.of(Component.text("Shop 2/2")), session.titles);
        assertEquals("date:6", ((StubItem) session.items[10]).label);
        assertNull(session.items[12]);

        backing.subList(2, backing.size()).clear();
        pager.refresh();
        assertEquals(0, pager.page());
        assertEquals(1, pager.totalPages());

        pager.setFilter(s -> s.startsWith("z"));
        assertSame(emptyIcon, session.items[layout.slotsOf('I')[3]]);

        AtomicInteger loads = new AtomicInteger();
        MenuLayout asyncLayout = MenuLayout.of("#########", "#..###..#", "#<#####>#");
        PaginatedMenu.PagedSymbols asyncSymbols = new PaginatedMenu.PagedSymbols('.', '<', '>', '#');
        FakeSession asyncSession = new FakeSession(asyncLayout.size());
        PaginatedMenu<String> asyncMenu = PaginatedMenu.<String>builder(asyncLayout, asyncSymbols)
                .asyncItems((page, size) -> {
                    loads.incrementAndGet();
                    List<String> slice = page == 0 ? List.of("a", "b", "c", "d") : List.of("e", "f");
                    return CompletableFuture.completedFuture(new PaginatedMenu.PageSlice<>(slice, 6));
                }, disabledIcon)
                .renderer((s, i) -> new StubItem(Material.PAPER, s));

        PaginatedSession<String> asyncPager = asyncMenu.openWithSession(asyncSession);
        assertEquals(2, loads.get());
        assertTrue(asyncPager.nextPage());
        assertEquals(2, loads.get());
        assertEquals("e", ((StubItem) asyncSession.items[10]).label);

        // Async page shrink: page 2 returns empty slice with totalItems=2 -> automatically re-fetches page 0
        AtomicInteger shrinkLoads = new AtomicInteger();
        FakeSession shrinkSession = new FakeSession(asyncLayout.size());
        PaginatedMenu<String> shrinkMenu = PaginatedMenu.<String>builder(asyncLayout, asyncSymbols)
                .asyncItems((page, size) -> {
                    int call = shrinkLoads.incrementAndGet();
                    if (call == 1) return CompletableFuture.completedFuture(new PaginatedMenu.PageSlice<>(List.of("a", "b", "c", "d"), 8));
                    if (call == 2) return CompletableFuture.completedFuture(new PaginatedMenu.PageSlice<>(List.of("e", "f", "g", "h"), 8));
                    if (page > 0) return CompletableFuture.completedFuture(new PaginatedMenu.PageSlice<>(List.of(), 2));
                    return CompletableFuture.completedFuture(new PaginatedMenu.PageSlice<>(List.of("x", "y"), 2));
                }, disabledIcon)
                .renderer((s, i) -> new StubItem(Material.PAPER, s));
        PaginatedSession<String> shrinkPager = shrinkMenu.openWithSession(shrinkSession);
        assertTrue(shrinkPager.nextPage());
        shrinkPager.refresh();
        assertEquals(0, shrinkPager.page());
        assertEquals("x", ((StubItem) shrinkSession.items[10]).label);
    }

    @Test
    void tabMenuSupportsSharedFrameAndFreeLayoutAndScrollMenuSupportsCustomSymbols() {
        FakeSession freeSession = new FakeSession(27);
        ItemStack active = new StubItem(Material.LIME_DYE, "on");
        ItemStack inactive = new StubItem(Material.GRAY_DYE, "off");
        ItemStack aItem = new StubItem(Material.GOLD_INGOT, "tabA");
        ItemStack bItem = new StubItem(Material.IRON_INGOT, "tabB");

        TabMenu.TabSession freeTabs = TabMenu.of(MenuKind.CHEST_3)
                .tab(new TabMenu.TabSpec("a", Component.text("Tab A"), 0, active, inactive, (t, s) -> {
                    s.setSlot(10, aItem, null);
                    s.setSlot(26, aItem, null);
                }))
                .tab(new TabMenu.TabSpec("b", Component.text("Tab B"), 1, active, inactive, (t, s) -> s.setSlot(13, bItem, null)))
                .openWithSession(freeSession);

        assertSame(aItem, freeSession.items[10]);
        assertSame(aItem, freeSession.items[26]);
        assertTrue(freeTabs.switchTab("b"));
        assertNull(freeSession.items[10]);
        assertNull(freeSession.items[26]);
        assertSame(bItem, freeSession.items[13]);
        assertSame(inactive, freeSession.items[0]);
        assertSame(active, freeSession.items[1]);
        assertEquals(List.of(Component.text("Tab B")), freeSession.titles);

        // Free-layout TabMenu with border preserves border slots across open & tab switches
        ItemStack border = new StubItem(Material.BLACK_STAINED_GLASS_PANE, "border");
        FakeSession borderSession = new FakeSession(27);
        borderSession.items[26] = border;
        TabMenu.TabSession borderedTabs = TabMenu.of(MenuKind.CHEST_3)
                .border(border)
                .tab(new TabMenu.TabSpec("a", Component.text("A"), 0, active, inactive, (t, s) -> s.setSlot(10, aItem, null)))
                .tab(new TabMenu.TabSpec("b", Component.text("B"), 1, active, inactive, (t, s) -> s.setSlot(11, bItem, null)))
                .openWithSession(borderSession);
        assertSame(border, borderSession.items[26]);
        assertTrue(borderedTabs.switchTab("b"));
        assertSame(border, borderSession.items[26]);
        assertNull(borderSession.items[10]);
        assertSame(bItem, borderSession.items[11]);

        MenuLayout scrollLayout = MenuLayout.of("XXXXUXXXX", "XOOXXXOOX", "XXXXDXXXX");
        FakeSession scrollSession = new FakeSession(27);
        ScrollMenu<String> scrollMenu = ScrollMenu.<String>builder(scrollLayout, 2, new ScrollMenu.ScrollSymbols('O', 'U', 'D', 'X'))
                .items(List.of("r0a", "r0b", "r1a", "r1b", "r2a", "r2b"))
                .renderer((s, i) -> new StubItem(Material.PAPER, s));
        assertNotNull(scrollMenu.asScreen());
        ScrollMenu.ScrollSession<String> scroll = scrollMenu.openWithSession(scrollSession);
        assertSame(scrollSession, scroll.session());

        assertEquals(1, scroll.maxRowOffset());
        assertTrue(scroll.scrollDown());
        assertEquals("r1a", ((StubItem) scrollSession.items[10]).label);
        assertEquals("r2b", ((StubItem) scrollSession.items[16]).label);
    }

    @Test
    void menuNavigatorHandlesStackReplaceBackDeferredEscAndStaleEpoch() {
        List<String> openedTitles = new ArrayList<>();
        List<Runnable> deferred = new ArrayList<>();
        AtomicInteger sessionEnds = new AtomicInteger();
        FakeBridge bridge = new FakeBridge(openedTitles, deferred);

        MenuNavigator nav = new MenuNavigator(bridge).backOnEsc(true).onSessionEnd(sessionEnds::incrementAndGet);
        nav.push(() -> MenuScreen.create(MenuKind.CHEST_3, Component.text("Root")));
        nav.push(() -> MenuScreen.create(MenuKind.CHEST_3, Component.text("Category")));
        nav.replace(() -> MenuScreen.create(MenuKind.CHEST_3, Component.text("CategoryV2")));
        assertEquals(List.of("Root", "Category", "CategoryV2"), openedTitles);

        bridge.simulateEscClose();
        assertEquals(1, deferred.size());
        deferred.removeFirst().run();
        assertEquals("Root", openedTitles.getLast());

        bridge.simulateEscClose();
        assertEquals(1, sessionEnds.get());

        nav.push(() -> MenuScreen.create(MenuKind.CHEST_3, Component.text("OldRoot")));
        nav.push(() -> MenuScreen.create(MenuKind.CHEST_3, Component.text("OldChild")));
        bridge.simulateEscClose();
        nav.push(() -> MenuScreen.create(MenuKind.CHEST_3, Component.text("NewOverride")));
        deferred.removeFirst().run();
        assertEquals("NewOverride", openedTitles.getLast());

        // Cancelled open clears stack and fires onSessionEnd
        bridge.cancelNextOpen = true;
        assertNull(nav.push(() -> MenuScreen.create(MenuKind.CHEST_3, Component.text("Blocked"))));
        assertEquals(0, nav.depth());
        assertEquals(2, sessionEnds.get());
    }

    @Test
    void filterConfirmRefreshBusExtensionsAndMenuTemplateWorkCleanly() {
        QueryFilterState q = QueryFilterState.EMPTY.withQuery("  Sword ").withCategory("weapons").withTag("tier", "epic");
        assertTrue(q.matchesText("Diamond Sword"));
        assertFalse(q.matchesText("Diamond Pickaxe"));
        assertEquals("epic", q.tag("tier"));

        AtomicLong clock = new AtomicLong(1_000_000_000L);
        SlotConfirmTracker confirm = new SlotConfirmTracker(2_000L, clock::get);
        FakeSession s = new FakeSession(9);
        ItemStack orig = new StubItem(Material.TNT, "delete");
        ItemStack warn = new StubItem(Material.RED_WOOL, "confirm");
        assertFalse(confirm.clickOrConfirm(s, 4, orig, warn));
        assertSame(warn, s.items[4]);
        assertTrue(confirm.clickOrConfirm(s, 4, orig, warn));
        assertSame(orig, s.items[4]);

        List<Runnable> queued = new ArrayList<>();
        AtomicInteger refreshes = new AtomicInteger();
        Key topic = Key.key("aether", "shop/prices");
        try (MenuRefreshBus bus = new MenuRefreshBus()) {
            bus.subscribeWithDispatch(s, topic, refreshes::incrementAndGet, queued::add);
            assertEquals(1, bus.publish(topic));
            assertEquals(0, bus.publish(topic));
            queued.removeFirst().run();
            assertEquals(1, refreshes.get());
            s.close();
            assertEquals(0, bus.publish(topic));
            assertEquals(0, bus.subscriberCount(topic));
        }

        MenuExtensionRegistry ext = new MenuExtensionRegistry();
        Key hub = Key.key("sky", "main");
        Key warpId = Key.key("sky", "warps");
        Key bankId = Key.key("sky", "bank");
        ext.register(new MenuExtensionRegistry.ExtensionItem(warpId, "as_warps", hub, 10, p -> true, p -> orig, c -> {}));
        ext.register(new MenuExtensionRegistry.ExtensionItem(bankId, "as_bank", hub, 50, p -> true, p -> warn, c -> {}));
        assertNotNull(ext.findPinned(hub, warpId, null));
        assertEquals(bankId, ext.resolveFlow(hub, Set.of(warpId), null).getFirst().id());
        assertEquals(1, ext.unregisterByOwner("as_warps"));

        YamlSection yaml = YamlLoader.parseString("""
                title: "<gold>Island Hub"
                options:
                  min-click-delay: 75
                  default-layout: main
                layout:
                  main:
                    - "#########"
                    - "#.......#"
                    - "#<#B#X#>#"
                  settings:
                    - "#########"
                    - "#.A.B.C.#"
                    - "#<#B#X#>#"
                icons:
                  "#":
                    material: GRAY_STAINED_GLASS_PANE
                    hide-tooltip: true
                  B:
                    material: EMERALD
                    name: "<green>Bank"
                    lore: ["<gray>Click to open"]
                    lore-mode: append
                    glint: true
                    rarity: EPIC
                    item-model: "aether:bank_icon"
                  C:
                    item: "ce:aether:coin"
                    name: "<gold>Coin"
                """);
        MenuTemplate tpl = MenuTemplate.parse(yaml);
        assertEquals(75L, tpl.minClickDelayMs());
        assertEquals(MenuKind.CHEST_3, tpl.defaultLayout().kind());
        assertEquals(MenuTemplate.LoreMode.APPEND, tpl.icon('B').loreMode());
        assertEquals("aether:bank_icon", tpl.icon('B').spec().rawComponents().get("minecraft:item_model"));
        assertEquals("ce:aether:coin", tpl.icon('C').spec().customItemId());

        List<Character> paintedSymbols = new ArrayList<>();
        MenuScreen materialized = tpl.createScreen("main", (sym, icon) -> {
            paintedSymbols.add(sym);
            return new StubItem(icon.material(), String.valueOf(sym));
        });
        assertEquals(MenuKind.CHEST_3, materialized.kind());
        assertTrue(paintedSymbols.contains('#'));
        assertTrue(paintedSymbols.contains('B'));

        assertThrows(ConfigDiagnostics.ValidationException.class, () -> MenuTemplate.parse(YamlLoader.parseString("""
                layout:
                  a: ["#########"]
                  b: ["#########", "#########"]
                """)));

        ConfigDiagnostics menuDiag = new ConfigDiagnostics();
        assertNull(MenuTemplate.parse(YamlLoader.parseString("""
                kind: UNKNOWN_KIND
                layout:
                  - "#########"
                icons:
                  AB:
                    material: NOT_A_MATERIAL
                """), menuDiag));
        assertTrue(menuDiag.errorCount() >= 2);
    }

    private static final class FakeBridge implements MenuNavigator.OpenBridge {
        private final List<String> openedTitles;
        private final List<Runnable> deferred;
        private @Nullable Runnable currentClose;
        private @Nullable FakeSession active;
        boolean cancelNextOpen;

        FakeBridge(List<String> openedTitles, List<Runnable> deferred) {
            this.openedTitles = openedTitles;
            this.deferred = deferred;
        }

        @Override
        public @Nullable MenuSession open(MenuScreen screen, Runnable onUnexpectedClose) {
            if (cancelNextOpen) { cancelNextOpen = false; return null; }
            openedTitles.add(((net.kyori.adventure.text.TextComponent) screen.title()).content());
            this.currentClose = onUnexpectedClose;
            this.active = new FakeSession(screen.size());
            return active;
        }

        @Override public void deferToEntity(Runnable task) { deferred.add(task); }
        @Override public void closeCurrent(@Nullable MenuSession current) { if (active != null) active.close(); }
        void simulateEscClose() { if (active != null) active.close(); if (currentClose != null) currentClose.run(); }
    }

    private static final class FakeSession implements MenuSession {
        final @Nullable ItemStack[] items;
        final List<Component> titles = new ArrayList<>();
        boolean closed;

        FakeSession(int size) { this.items = new ItemStack[size]; }

        @Override public Player viewer() { throw new UnsupportedOperationException(); }
        @Override public int size() { return items.length; }
        @Override public boolean isClosed() { return closed; }
        @Override public void updateSlot(int slot, @Nullable ItemStack item) { items[slot] = item; }
        @Override public void setSlot(int slot, @Nullable ItemStack item, @Nullable Consumer<MenuClick> onClick) { items[slot] = item; }
        @Override public void setAsyncSlot(int slot, @Nullable ItemStack p, CompletableFuture<@Nullable ItemStack> f, @Nullable Consumer<MenuClick> c) { items[slot] = p; }
        @Override public void invalidateAsyncSlot(int slot) {}
        @Override public void invalidateAllAsyncSlots() {}
        @Override public void runSlotGuarded(int slot, @Nullable ItemStack o, CompletableFuture<?> t, @Nullable ItemStack r) {}
        @Override public void updateTitle(Component newTitle) { titles.add(newTitle); }
        @Override public @Nullable ItemStack stagingItem(int slot) { return null; }
        @Override public List<ItemStack> drainStagingItems() { return List.of(); }
        @Override public void broadcastChanges() {}
        @Override public void close() { closed = true; }
    }

    private static final class StubItem extends ItemStack {
        private final Material material;
        final String label;

        StubItem(Material material, String label) {
            super();
            this.material = material;
            this.label = label;
        }

        @Override public Material getType() { return material; }
        @Override public boolean isEmpty() { return false; }
        @Override public int getAmount() { return 1; }
    }
}
