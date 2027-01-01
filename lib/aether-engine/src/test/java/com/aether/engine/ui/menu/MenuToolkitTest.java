package com.aether.engine.ui.menu;

import com.aether.engine.session.SessionRegistry;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.engine.ui.view.container.ContainerTemplate;
import com.aether.engine.ui.view.core.QueryFilterState;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewNavHub;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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

final class MenuToolkitTest {
    @org.junit.jupiter.api.BeforeAll
    static void bootstrap() {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }


    @Test
    void backgroundRefreshCannotReplaceConfirmation() {
        var hub = new ViewNavHub(SessionRegistry.forStandalone());
        var viewer = UUID.randomUUID();
        var editor = new ViewDataSource.PrevSnapshot("sky:editor", "", 1, Map.of(), Map.of());
        var confirm = new ViewDataSource.PrevSnapshot("sky:confirm", "", 1, Map.of("action", "apply"), Map.of());
        hub.push(viewer, new ViewNavHub.NavFrame(editor, () -> {}));
        hub.push(viewer, new ViewNavHub.NavFrame(confirm, () -> {}));
        hub.updateTop(viewer, new ViewNavHub.NavFrame(editor, () -> {}));
        assertSame(confirm, hub.topSnapshot(viewer));
        assertSame(editor, hub.previousSnapshot(viewer));
        assertTrue(hub.back(viewer));
        var next = new ViewDataSource.PrevSnapshot("sky:editor", "", 2, Map.of(), Map.of());
        hub.updateTop(viewer, new ViewNavHub.NavFrame(next, () -> {}));
        assertSame(next, hub.topSnapshot(viewer));
    }

    @Test
    void menuNavHubHandlesStackSnapshotsTransitionsDepthCapAndEpoch() {
        ViewNavHub hub = new ViewNavHub(SessionRegistry.forStandalone());
        UUID pid = UUID.randomUUID();
        List<String> reopened = new ArrayList<>();
        var rootSnap = new ViewDataSource.PrevSnapshot("hub", "main", 1, Map.of(), Map.of());
        var childSnap = new ViewDataSource.PrevSnapshot("detail", "info", 2, Map.of("id", "fox"), Map.of());

        assertEquals(1, hub.push(pid, new ViewNavHub.NavFrame(rootSnap, () -> reopened.add("root"))));
        assertEquals(2, hub.push(pid, new ViewNavHub.NavFrame(childSnap, () -> reopened.add("child"))));
        assertTrue(hub.canGoBack(pid));
        assertEquals("hub", hub.previousSnapshot(pid).menuId());

        long before = hub.epoch(pid);
        assertTrue(hub.back(pid));
        assertEquals(List.of("root"), reopened);
        assertEquals(1, hub.depth(pid));
        assertTrue(hub.epoch(pid) > before);
        assertFalse(hub.back(pid));
        assertEquals(0, hub.depth(pid));

        for (int i = 0; i < ViewNavHub.MAX_DEPTH + 4; i++) {
            String id = "m" + i;
            hub.push(pid, new ViewNavHub.NavFrame(
                    new ViewDataSource.PrevSnapshot(id, "default", 1, Map.of(), Map.of()), () -> {}
            ));
        }
        assertEquals(ViewNavHub.MAX_DEPTH, hub.depth(pid));
        hub.clear(pid);
        assertEquals(0, hub.depth(pid));
    }

    @Test
    void filterConfirmRefreshBusExtensionsAndContainerTemplateWorkCleanly() {
        QueryFilterState q = QueryFilterState.EMPTY.withQuery("  Sword ").withCategory("weapons").withTag("tier", "epic");
        assertTrue(q.matchesText("Diamond Sword"));
        assertFalse(q.matchesText("Diamond Pickaxe"));
        assertEquals("epic", q.tag("tier"));

        AtomicLong clock = new AtomicLong(1_000_000_000L);
        SlotConfirmTracker confirm = new SlotConfirmTracker(2_000L, clock::get);
        FakeSession s = new FakeSession(9);
        ItemStack orig = new StubItem(Material.TNT);
        ItemStack warn = new StubItem(Material.RED_WOOL);
        assertFalse(confirm.clickOrConfirm(s, 4, orig, warn));
        assertSame(warn, s.items[4]);
        assertTrue(confirm.clickOrConfirm(s, 4, orig, warn));
        assertSame(orig, s.items[4]);
        assertEquals(-1, confirm.arm(2, 1_500L));
        assertTrue(confirm.isArmed(2));
        assertEquals(2, confirm.arm(5, 1_500L));
        assertFalse(confirm.isArmed(2));
        assertTrue(confirm.isArmed(5));
        clock.addAndGet(2_000_000_000L);
        assertFalse(confirm.isArmed(5));

        List<Runnable> queued = new ArrayList<>();
        AtomicInteger refreshes = new AtomicInteger();
        Key topic = Key.key("aether", "shop/prices");
        try (MenuRefreshBus bus = new MenuRefreshBus()) {
            Key inventory = Key.key("aether", "shop/inventory");
            bus.subscribeWithDispatch(s, Set.of(topic, inventory), refreshes::incrementAndGet, (task, retire) -> queued.add(task));
            assertEquals(1, bus.publish(topic));
            assertEquals(0, bus.publish(inventory));
            assertEquals(0, bus.publish(topic));
            queued.removeFirst().run();
            assertEquals(1, refreshes.get());
            s.close();
            assertEquals(0, bus.publish(topic));
            assertEquals(0, bus.subscriberCount(topic));
            assertEquals(0, bus.subscriberCount(inventory));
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
                    display:
                      material: GRAY_STAINED_GLASS_PANE
                      hidetooltip: true
                  B:
                    display:
                      material: EMERALD
                      name: "<green>Bank"
                      lore: ["<gray>Click to open"]
                      glint: true
                      rarity: EPIC
                      item_model: "aether:bank_icon"
                  C:
                    display:
                      item: "ce:aether:coin"
                      name: "<gold>Coin"
                """);
        ContainerTemplate tpl = ContainerTemplate.parse(yaml);
        assertEquals(75L, tpl.minClickDelayMs());
        assertEquals(MenuKind.CHEST_3, tpl.defaultLayout().kind());
        assertNotNull(tpl.slotRule('B'));
        assertNotNull(tpl.slotRule('B').primaryDisplay());
        assertEquals("aether:bank_icon", tpl.slotRule('B').primaryDisplay().rawComponents().get("minecraft:item_model"));
        assertEquals("ce:aether:coin", tpl.slotRule('C').primaryDisplay().customItemId());
        assertEquals("Island Hub", PlainTextComponentSerializer.plainText().serialize(tpl.titleFor("main").render()));

        ConfigDiagnostics codecDiag = new ConfigDiagnostics();
        ContainerTemplate viaCodec = ContainerTemplate.codec().decode(yaml, codecDiag);
        assertNotNull(viaCodec);
        assertFalse(codecDiag.hasErrors());
        assertEquals(0, codecDiag.warningCount());

        assertThrows(ConfigDiagnostics.ValidationException.class, () -> ContainerTemplate.parse(YamlLoader.parseString("""
                layout:
                  a: ["#########"]
                  b: ["#########", "#########"]
                """)));

        ConfigDiagnostics menuDiag = new ConfigDiagnostics();
        assertNull(ContainerTemplate.parse(YamlLoader.parseString("""
                kind: UNKNOWN_KIND
                layout:
                  - "#########"
                icons:
                  AB:
                    display:
                      material: NOT_A_MATERIAL
                """), menuDiag));
        assertTrue(menuDiag.errorCount() >= 2);
    }

    private static final class FakeSession implements MenuSession {
        final @Nullable ItemStack[] items;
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
        @Override public void updateTitle(Component newTitle) {}
        @Override public @Nullable ItemStack stagingItem(int slot) { return null; }
        @Override public List<ItemStack> drainStagingItems() { return List.of(); }
        @Override public void broadcastChanges() {}
        @Override public void close() { closed = true; }
    }

    private static final class StubItem extends ItemStack {
        private final Material material;

        StubItem(Material material) {
            super();
            this.material = material;
        }

        @Override public Material getType() { return material; }
        @Override public boolean isEmpty() { return false; }
        @Override public int getAmount() { return 1; }
    }

    @Test
    void consumingConfirmationRetainsParentDraftAndInvalidatesOutstandingRender() {
        var hub = new ViewNavHub(SessionRegistry.forStandalone());
        var id = UUID.randomUUID();
        var hits = new java.util.concurrent.atomic.AtomicInteger();
        hub.push(id, new ViewNavHub.NavFrame(new com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot(
                "list", "main", 3, java.util.Map.of("query", "stone"), java.util.Map.of()), hits::incrementAndGet));
        hub.push(id, new ViewNavHub.NavFrame(new com.aether.engine.ui.view.core.ViewDataSource.PrevSnapshot(
                "review", "main", 1, java.util.Map.of(), java.util.Map.of()), () -> org.junit.jupiter.api.Assertions.fail("spent review")));
        long before = hub.epoch(id);
        assertFalse(hub.discardTop(id, "list"));
        assertTrue(hub.discardTop(id, "review"));
        assertFalse(hub.discardTop(id, "review"));
        assertTrue(hub.epoch(id) > before);
        assertEquals(0, hits.get());
        assertTrue(hub.reopenTop(id));
        assertEquals(1, hits.get());
        assertEquals(3, hub.topSnapshot(id).page());
        assertEquals("stone", hub.topSnapshot(id).args().get("query"));
        hub.clear(id);
        assertFalse(hub.reopenTop(id));
        hub.close();
    }

    @Test
    void asyncNavigationReleasesOnThrowCancellationFailureAndOverlap() {
        var hub = new ViewNavHub(SessionRegistry.forStandalone());
        var id = UUID.randomUUID();
        assertThrows(IllegalStateException.class, () -> hub.duringTransition(id, () -> {
            throw new IllegalStateException("not submitted");
        }));
        assertFalse(hub.isInTransition(id));
        var first = hub.duringTransition(id, CompletableFuture::new);
        var second = hub.duringTransition(id, CompletableFuture::new);
        first.cancel(false);
        assertTrue(hub.isInTransition(id));
        second.completeExceptionally(new IllegalStateException("load"));
        assertFalse(hub.isInTransition(id));
        var abandoned = hub.duringTransition(id, CompletableFuture::new);
        hub.clear(id);
        var replacement = hub.duringTransition(id, CompletableFuture::new);
        abandoned.complete(null);
        assertTrue(hub.isInTransition(id));
        replacement.complete(null);
        assertFalse(hub.isInTransition(id));
        hub.close();
    }
}
