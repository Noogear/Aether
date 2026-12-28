package com.aether.engine.ui.view.container;

import com.aether.engine.session.SessionRegistry;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.menu.MenuExtensionRegistry;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.core.ViewCatalog;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewDataSource.PageResult;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewNavHub;
import com.aether.engine.ui.view.internal.ViewBridge;
import io.papermc.paper.datacomponent.DataComponentType;
import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemLore;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ContainerViewRuntimeTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void exercisesVarsLayoutsSourcesPagesFiltersArmDelayAndFeedbackActions() {
        ContainerTemplate tpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: hub
                title:
                  main: "Main {source.count}/{source.total} p{page.current}/{page.total} {var.qty}"
                  alt: "Alt {menu.layout} {player.name} {arg.origin}"
                vars:
                  qty: "1"
                  flag: "false"
                  snd: "minecraft:ui.button.click"
                events:
                  open: ["sound: minecraft:block.chest.open 0.5 1.1"]
                  close: ["sound: minecraft:block.chest.close 0.4 0.9"]
                layout:
                  main:
                    - "#PPPPPP##"
                    - "L<>FVADTR"
                    - "M@C##S##X"
                  alt:
                    - "#########"
                    - "L########"
                    - "########X"
                icons:
                  "#": { display: { material: GRAY_STAINED_GLASS_PANE, hide-tooltip: true } }
                  P:
                    source: items
                    display:
                      name: "{item.name} #{slot.global_number}"
                      lore: ["{item.lore}", "", "{pet.tag} {source@sec.count} {page@sec.current} {filter@sec.query}"]
                    icons:
                      - condition: "!{slot.has_item}"
                        display: { material: AIR }
                    actions:
                      left: ["player: pick {pet.id} {click.type} {click.hotbar}"]
                      right: ["console: audit {player.name} {item.name}"]
                  "<": { display: { material: ARROW }, actions: ["page: prev"] }
                  ">": { display: { material: ARROW }, actions: ["page: next"] }
                  L: { display: { material: COMPASS }, actions: { left: ["layout: alt"], right: ["layout: main"] } }
                  F:
                    display: { material: HOPPER }
                    actions:
                      left: ["filter: query fox", "filter: category fire", "filter: sort power", "filter: tag rarity epic"]
                      right: ["filter: sort toggle", "filter: tag rarity clear", "filter: category clear"]
                      middle: ["filter: clear"]
                      shift_left: ["filter@sec: query sec_q", "page@sec: 2"]
                  V: { display: { material: GOLD_NUGGET }, actions: { left: ["inc: qty 5;1;10", "toggle: flag"], right: ["set: qty 3"] } }
                  A:
                    display: { material: LEAD, name: "ARM ME" }
                    actions: ["arm: 2000"]
                    icons:
                      - condition: "{slot.armed}"
                        display: { material: RED_CONCRETE, name: "CONFIRMED" }
                        actions: ["message: <green>Armed OK"]
                  D: { display: { material: CLOCK }, actions: ["delay: 10", "actionbar: <yellow>Delayed {var.qty}"] }
                  T: { display: { material: BELL }, actions: ["title: <gold>Hi;<gray>Sub;2;10;3", "sound: {var.snd} 0.7 1.3"] }
                  R: { display: { material: SUNFLOWER }, actions: { left: ["refresh: A"], right: ["refresh"] } }
                  M: { display: { material: PAPER }, actions: ["page: last"] }
                  "@":
                    source: sec
                    display: { material: EMERALD, name: "{sec.name}" }
                    icons:
                      - condition: "!{slot.has_item}"
                        display: { material: AIR }
                  C: { display: { material: BARRIER }, actions: ["close: silent"] }
                  S: { display: { material: BARRIER }, actions: ["page: first"] }
                  X: { display: { material: BARRIER }, actions: ["close"] }
                """));

        List<Entry> entries = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            String id = i <= 2 ? "fox_" + i : "wolf_" + i;
            TestItem proto = new TestItem(Material.BONE, Component.text("Pet" + i), List.of(Component.text("L" + i)));
            entries.add(Entry.of(proto, Map.of("pet.id", id, "pet.tag", "T" + i)));
        }
        ViewDataSource primary = ViewDataSource.syncFiltered(ctx -> entries,
                (e, f) -> !f.hasQuery() || e.params().string("pet.id").contains(f.query()));
        ViewDataSource secondary = ViewDataSource.sync(ctx -> List.of(
                Entry.of(null, Map.of("sec.name", "S1")),
                Entry.of(null, Map.of("sec.name", "S2"))));

        Player alice = stubPlayer("Alice", Set.of());
        TestBridge bridge = new TestBridge();
        ViewNavHub hub = new ViewNavHub(SessionRegistry.forStandalone());
        ContainerSession session = ContainerView.of(tpl).arg("origin", "cmd")
                .source("items", primary).source("sec", secondary).navHub(hub)
                .openWithBridge(alice, bridge);
        assertNotNull(session);
        assertEquals(List.of("minecraft:block.chest.open:0.5:1.1"), bridge.sounds);
        assertEquals("Main 8/8 p1/2 1", bridge.currentTitle());

        int borderRendersBefore = bridge.renderCount('#');
        assertEquals("Pet1 #1", bridge.slotName(1));
        bridge.click(1, MenuClick.Action.LEFT, 2);
        assertEquals(List.of("pick fox_1 LEFT 3"), bridge.playerCommands);
        bridge.click(1, MenuClick.Action.RIGHT);
        assertEquals(List.of("audit Alice Pet1"), bridge.consoleCommands);

        bridge.click(11, MenuClick.Action.LEFT); // '>' next page
        assertEquals(2, session.pageOf("items"));
        assertEquals("Pet7 #7", bridge.slotName(1));
        bridge.click(10, MenuClick.Action.LEFT); // '<' prev page
        assertEquals(1, session.pageOf("items"));
        bridge.click(18, MenuClick.Action.LEFT); // 'M' last
        assertEquals(2, session.pageOf("items"));
        bridge.click(23, MenuClick.Action.LEFT); // 'S' first
        assertEquals(1, session.pageOf("items"));

        bridge.click(12, MenuClick.Action.LEFT); // 'F' filter query/category/sort/tag
        assertEquals("fox", session.filterOf("items").query());
        assertEquals("fire", session.filterOf("items").category());
        assertEquals("epic", session.filterOf("items").tag("rarity"));
        assertEquals("Main 2/8 p1/1 1", bridge.currentTitle());
        bridge.click(12, MenuClick.Action.RIGHT);
        assertFalse(session.filterOf("items").ascending());
        assertNull(session.filterOf("items").category());
        bridge.click(12, MenuClick.Action.SHIFT_LEFT);
        assertEquals("sec_q", session.filterOf("sec").query());
        assertEquals(2, session.pageOf("sec"));
        bridge.click(12, MenuClick.Action.MIDDLE);
        assertTrue(session.filterOf("items").isEmpty());

        bridge.click(13, MenuClick.Action.LEFT); // 'V' inc + toggle
        assertEquals("6", session.var("qty"));
        assertEquals("true", session.var("flag"));
        bridge.click(13, MenuClick.Action.LEFT);
        assertEquals("10", session.var("qty")); // clamped at 10
        bridge.click(13, MenuClick.Action.RIGHT);
        assertEquals("3", session.var("qty"));

        bridge.click(14, MenuClick.Action.LEFT); // 'A' arm 2000ms
        assertEquals("CONFIRMED", bridge.slotName(14));
        bridge.click(14, MenuClick.Action.LEFT);
        assertEquals(List.of("Armed OK"), bridge.messages);
        bridge.click(14, MenuClick.Action.LEFT); // still armed -> clicking another slot auto-disarms
        bridge.click(17, MenuClick.Action.LEFT); // 'R' refresh: A
        assertEquals("ARM ME", bridge.slotName(14));
        bridge.click(14, MenuClick.Action.LEFT);
        bridge.advanceMillis(2500);
        bridge.click(17, MenuClick.Action.RIGHT); // full refresh; static '#' stays cached!
        assertEquals("ARM ME", bridge.slotName(14));
        assertEquals(borderRendersBefore, bridge.renderCount('#'));

        bridge.click(15, MenuClick.Action.LEFT); // 'D' delay 10
        assertTrue(bridge.actionBars.isEmpty());
        bridge.runNextDelayed();
        assertEquals(List.of("Delayed 3"), bridge.actionBars);

        bridge.click(16, MenuClick.Action.LEFT); // 'T' title + dynamic sound
        assertEquals(List.of("Hi|Sub|2|10|3"), bridge.titles);
        assertTrue(bridge.sounds.contains("minecraft:ui.button.click:0.7:1.3"));

        bridge.click(9, MenuClick.Action.LEFT); // 'L' switch layout -> alt
        assertEquals("alt", session.activeLayoutId());
        assertEquals("Alt alt Alice cmd", bridge.currentTitle());
        bridge.click(9, MenuClick.Action.RIGHT); // switch back -> main
        assertEquals("main", session.activeLayoutId());

        int closeSoundsBefore = bridge.sounds.size();
        bridge.click(20, MenuClick.Action.LEFT); // 'C' close: silent
        assertTrue(session.isClosed());
        assertEquals(closeSoundsBefore, bridge.sounds.size());
    }

    @Test
    void handlesPromptCancelSubmitUntrustedReturnAndConfirmWaitForResponseClose() {
        ContainerTemplate tpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: dlg
                title: "Dlg {var.qty:-1}"
                layout:
                  - "P#C#Q####"
                icons:
                  "#": { display: { material: GRAY_STAINED_GLASS_PANE } }
                  P:
                    display: { material: ANVIL }
                    actions:
                      - "prompt: _qty;<gold>Qty;<gray>1-64;{var.qty:-1};3"
                      - condition: "is_int({var._qty}) && {var._qty} >= 1 && {var._qty} <= 64"
                        deny:
                          - "actionbar: <red>Bad {var._qty}"
                          - "return"
                      - "set: qty {var._qty}"
                      - "message: <green>Set {var.qty}"
                  C:
                    display: { material: TNT }
                    actions:
                      - "confirm: <red>Del;<gray>Sure?;<red>Yes;<gray>No"
                      - "player: del now"
                      - "close: silent"
                  Q:
                    display: { material: BELL }
                    actions:
                      - "confirm: <gold>Keep;<gray>Stay?;<green>OK;<gray>Cancel"
                      - "message: <green>Kept"
                """));
        Player alice = stubPlayer("Alice", Set.of());
        TestBridge bridge = new TestBridge();
        ContainerSession session = ContainerView.of(tpl).openWithBridge(alice, bridge);
        assertNotNull(session);

        // Prompt cancel silently resumes menu without running continuation
        bridge.click(0, MenuClick.Action.LEFT);
        assertTrue(session.isSuspended());
        bridge.flushDeferred();
        assertNotNull(bridge.pendingPromptCancel);
        bridge.pendingPromptCancel.run();
        assertFalse(session.isSuspended());
        assertEquals(0, bridge.messages.size());

        // Prompt submit invalid input containing MiniMessage tags -> escaped & aborted by return
        bridge.click(0, MenuClick.Action.LEFT);
        bridge.flushDeferred();
        bridge.pendingPromptSubmit.accept("<red>hack");
        assertEquals(List.of("Bad <red>hack"), bridge.actionBars);
        assertNull(session.var("qty"));
        assertFalse(session.isSuspended());

        // Prompt submit valid input -> updates var and resumes menu
        bridge.click(0, MenuClick.Action.LEFT);
        bridge.flushDeferred();
        bridge.pendingPromptSubmit.accept("25");
        assertEquals("25", session.var("qty"));
        assertEquals(List.of("Set 25"), bridge.messages);

        // Confirm with no close -> resumes menu without calling closeDialog
        bridge.click(4, MenuClick.Action.LEFT);
        bridge.flushDeferred();
        bridge.pendingConfirmOk.run();
        assertEquals(0, bridge.closeDialogCalls);
        assertFalse(session.isClosed());

        // Confirm whose continuation calls close -> triggers WAIT_FOR_RESPONSE closeDialog() fallback
        bridge.click(2, MenuClick.Action.LEFT);
        bridge.flushDeferred();
        bridge.pendingConfirmOk.run();
        assertEquals(List.of("del now"), bridge.playerCommands);
        assertTrue(session.isClosed());
        assertEquals(1, bridge.closeDialogCalls);
    }

    @Test
    void navHubOpenBackEscTransitionGuardAndQuitCleanupWorkTogether() {
        ContainerTemplate parentTpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: bag
                title: "Bag"
                options: { back-on-esc: true }
                events:
                  close: ["message: bag-closed"]
                layout: ["O#G######"]
                icons:
                  "#": { display: { material: GRAY_STAINED_GLASS_PANE } }
                  O: { display: { material: CHEST }, actions: ["open: silent detail@info pet=fox"] }
                  G: { display: { material: COMPASS }, actions: ["player: open_child_via_cmd"] }
                """));
        ContainerTemplate childTpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: detail
                title: "Detail {arg.pet} from {prev.menu} d={menu.depth}"
                options: { back-on-esc: true }
                events:
                  close: ["message: detail-closed"]
                layout:
                  main: ["B########"]
                  info: ["B#X######"]
                icons:
                  "#": { display: { material: GRAY_STAINED_GLASS_PANE } }
                  B: { display: { material: ARROW }, actions: ["back: silent"] }
                  X: { display: { material: BARRIER }, actions: ["close"] }
                """));

        Player alice = stubPlayer("Alice", Set.of());
        TestBridge bridge = new TestBridge();
        ViewNavHub hub = new ViewNavHub(SessionRegistry.forStandalone());
        ViewCatalog catalog = new ViewCatalog("pets");
        ContainerSession[] childRef = new ContainerSession[1];
        catalog.register("detail", childTpl, req -> {
            var b = ContainerView.of(childTpl).catalog(catalog).menuId(req.qualifiedId()).args(req.args()).navHub(hub);
            if (req.layoutId() != null) b.initialLayout(req.layoutId());
            childRef[0] = b.openWithBridge(req.viewer(), bridge);
            return childRef[0] != null;
        });

        ContainerSession parent = ContainerView.of(parentTpl).catalog(catalog).navHub(hub).openWithBridge(alice, bridge);
        assertNotNull(parent);
        assertEquals(1, hub.depth(alice.getUniqueId()));

        // Open child via silent open: with @layout and arg; parent close event suppressed
        bridge.click(0, MenuClick.Action.LEFT);
        assertTrue(parent.isClosed());
        assertNotNull(childRef[0]);
        assertEquals("info", childRef[0].activeLayoutId());
        assertEquals("Detail fox from pets:bag d=2", bridge.currentTitle());
        assertEquals(2, hub.depth(alice.getUniqueId()));
        assertTrue(bridge.messages.isEmpty());

        // Back via ESC on child triggers deferred reopen of parent
        bridge.simulateEscClose();
        assertEquals(0, bridge.messages.size());
        bridge.flushDeferred();
        assertEquals("Bag", bridge.currentTitle());
        assertEquals(1, hub.depth(alice.getUniqueId()));

        // Re-open child via player command transition guard (stack must remain intact!)
        bridge.commandHook = cmd -> {
            if ("open_child_via_cmd".equals(cmd)) catalog.open(alice, "detail", "main", Map.of("pet", "wolf"));
        };
        bridge.click(2, MenuClick.Action.LEFT);
        assertEquals("Detail wolf from pets:bag d=2", bridge.currentTitle());
        assertEquals(2, hub.depth(alice.getUniqueId()));

        // Explicit back: silent returns to Bag
        bridge.click(0, MenuClick.Action.LEFT);
        assertEquals("Bag", bridge.currentTitle());
        assertEquals(1, hub.depth(alice.getUniqueId()));

        // Disconnect clears stack
        hub.clear(alice.getUniqueId());
        assertEquals(0, hub.depth(alice.getUniqueId()));
    }

    @Test
    void asyncDataSourceSingleFlightAndExtensionsBindingWork() {
        ContainerTemplate asyncTpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: async_demo
                title: "Async"
                layout: ["PPP#E####"]
                icons:
                  "#": { display: { material: GRAY_STAINED_GLASS_PANE } }
                  P:
                    source: async_src
                    display: { material: PAPER, name: "{row.label}" }
                    icons:
                      - condition: "{source.loading} && {slot.is_center}"
                        display: { material: CLOCK, name: "LOADING" }
                      - condition: "!{slot.has_item}"
                        display: { material: AIR }
                  E:
                    source: "@extensions"
                    display: { name: "EXT" }
                    icons:
                      - condition: "!{slot.has_item}"
                        display: { material: AIR }
                """));

        List<CompletableFuture<PageResult>> futures = new ArrayList<>();
        ViewDataSource asyncSrc = ViewDataSource.async((ctx, p, s) -> {
            CompletableFuture<PageResult> f = new CompletableFuture<>();
            futures.add(f);
            return f;
        });

        MenuExtensionRegistry ext = new MenuExtensionRegistry();
        Key hubKey = Key.key("test", "hub");
        AtomicInteger extClicks = new AtomicInteger();
        ext.register(new MenuExtensionRegistry.ExtensionItem(Key.key("ext", "one"), "addon", hubKey, 10,
                p -> true, p -> new TestItem(Material.EMERALD, Component.text("AddonBtn"), List.of()), c -> extClicks.incrementAndGet()));

        Player alice = stubPlayer("Alice", Set.of());
        TestBridge bridge = new TestBridge();
        ContainerSession session = ContainerView.of(asyncTpl)
                .source("async_src", asyncSrc)
                .extensions(ext, hubKey)
                .openWithBridge(alice, bridge);
        assertNotNull(session);
        assertEquals("LOADING", bridge.slotName(1));
        assertEquals(1, futures.size());

        // Click extension slot dispatches native extension handler
        bridge.click(4, MenuClick.Action.LEFT);
        assertEquals(1, extClicks.get());

        // Trigger a second load before first finishes -> stale first completion must be discarded
        session.refresh();
        assertEquals(2, futures.size());
        futures.get(1).complete(new PageResult(List.of(Entry.of(null, Map.of("row.label", "FRESH"))), 1, 1));
        assertEquals("FRESH", bridge.slotName(0));
        futures.get(0).complete(new PageResult(List.of(Entry.of(null, Map.of("row.label", "STALE"))), 1, 1));
        assertEquals("FRESH", bridge.slotName(0));

        session.refresh();
        futures.get(2).completeExceptionally(new IllegalStateException("failed read"));
        assertNotEquals("FRESH", bridge.slotName(0));
        session.refresh();
        var late = futures.get(3);
        session.close();
        var before = bridge.slotName(0);
        late.complete(new PageResult(List.of(Entry.of(null, Map.of("row.label", "LATE"))), 1, 1));
        assertEquals(before, bridge.slotName(0));
    }

    @Test
    void declarativeScrollStrategySupportsArbitraryStepClampingPlaceholdersAndFilterReset() {
        ContainerTemplate tpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: log_scroll
                title: "S {scroll.start}-{scroll.end}/{source.count} off={scroll.offset}/{scroll.max} st={scroll.step} p={scroll.has_prev} n={scroll.has_next}"
                layout:
                  - "#SSSS####"
                  - "UD+-TBFEX"
                icons:
                  "#": { display: { material: GRAY_STAINED_GLASS_PANE } }
                  S:
                    source: logs
                    scroll-step: 2
                    display: { material: PAPER, name: "{log.name} #{slot.global_number}" }
                    icons:
                      - condition: "!{slot.has_item}"
                        display: { material: AIR }
                  U: { display: { material: ARROW }, actions: ["scroll: up"] }
                  D: { display: { material: ARROW }, actions: ["scroll: down"] }
                  "+": { display: { material: ARROW }, actions: ["scroll: +1"] }
                  "-": { display: { material: ARROW }, actions: ["scroll: -1"] }
                  T: { display: { material: ARROW }, actions: ["scroll: top"] }
                  B: { display: { material: ARROW }, actions: ["scroll: bottom"] }
                  F: { display: { material: HOPPER }, actions: ["filter: query hot"] }
                  E: { display: { material: COMPASS }, actions: ["scroll: 1"] }
                  X: { display: { material: BARRIER }, actions: ["close"] }
                """));

        List<Entry> backing = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            String name = i <= 2 ? "hot_" + i : "log_" + i;
            backing.add(Entry.of(null, Map.of("log.name", name)));
        }
        ViewDataSource source = ViewDataSource.syncFiltered(
                ctx -> backing,
                (e, f) -> !f.hasQuery() || e.params().string("log.name").contains(f.query())
        );

        Player alice = stubPlayer("Alice", Set.of());
        TestBridge bridge = new TestBridge();
        ContainerSession session = ContainerView.of(tpl).source("logs", source).openWithBridge(alice, bridge);
        assertNotNull(session);
        assertEquals(0, session.scrollOffsetOf("logs"));
        assertEquals("S 1-4/9 off=0/5 st=2 p=false n=true", bridge.currentTitle());
        assertEquals("hot_1 #1", bridge.slotName(1));
        assertEquals("log_4 #4", bridge.slotName(4));

        bridge.click(10, MenuClick.Action.LEFT); // 'D' scroll: down (step 2)
        assertEquals(2, session.scrollOffsetOf("logs"));
        assertEquals("S 3-6/9 off=2/5 st=2 p=true n=true", bridge.currentTitle());
        assertEquals("log_3 #3", bridge.slotName(1));
        assertEquals("log_6 #6", bridge.slotName(4));

        bridge.click(11, MenuClick.Action.LEFT); // '+' scroll: +1
        assertEquals(3, session.scrollOffsetOf("logs"));
        assertEquals("log_4 #4", bridge.slotName(1));

        bridge.click(14, MenuClick.Action.LEFT); // 'B' scroll: bottom -> max=5
        assertEquals(5, session.scrollOffsetOf("logs"));
        assertEquals("S 6-9/9 off=5/5 st=2 p=true n=false", bridge.currentTitle());
        assertEquals("log_6 #6", bridge.slotName(1));
        assertEquals("log_9 #9", bridge.slotName(4));

        bridge.click(9, MenuClick.Action.LEFT); // 'U' scroll: up -> 5 - 2 = 3
        assertEquals(3, session.scrollOffsetOf("logs"));

        bridge.click(12, MenuClick.Action.LEFT); // '-' scroll: -1 -> 2
        assertEquals(2, session.scrollOffsetOf("logs"));

        bridge.click(13, MenuClick.Action.LEFT); // 'T' scroll: top -> 0
        assertEquals(0, session.scrollOffsetOf("logs"));

        bridge.click(14, MenuClick.Action.LEFT); // 'B' scroll: bottom -> 5
        assertEquals(5, session.scrollOffsetOf("logs"));

        // Backing list shrinks from 9 to 6 while scrolled at offset 5 -> clamps to maxOffset=2
        backing.subList(6, backing.size()).clear();
        session.refresh();
        assertEquals(2, session.scrollOffsetOf("logs"));
        assertEquals("log_6 #6", bridge.slotName(4));

        bridge.click(16, MenuClick.Action.LEFT); // 'E' scroll: 1
        assertEquals(1, session.scrollOffsetOf("logs"));
        assertEquals("hot_2 #2", bridge.slotName(1));

        bridge.click(15, MenuClick.Action.LEFT); // 'F' filter resets scroll offset to 0
        assertEquals(0, session.scrollOffsetOf("logs"));
        assertEquals("S 1-2/2 off=0/0 st=2 p=false n=false", bridge.currentTitle());

        // Overflow / out-of-int-range scroll action reports clean diagnostic instead of throwing
        ConfigDiagnostics overflowDiag = new ConfigDiagnostics();
        ContainerTemplate.parse(YamlLoader.parseString("""
                id: bad_scroll
                layout: ["A########"]
                icons:
                  "#": { display: { material: STONE } }
                  A: { display: { material: ARROW }, actions: ["scroll: 9999999999"] }
                """), overflowDiag);
        assertTrue(overflowDiag.hasErrors());

        // Async source shrink after scrolling clamps offset and refetches cleanly; huge step never overflows negative
        ContainerTemplate asyncScrollTpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: async_scroll
                title: "A off={scroll.offset}/{scroll.max} {scroll.start}-{scroll.end}/{source.count}"
                layout: ["SSSSBN###"]
                icons:
                  "#": { display: { material: STONE } }
                  S:
                    source: logs
                    scroll-step: 2
                    display: { material: PAPER, name: "{log.name}" }
                    icons:
                      - condition: "!{slot.has_item}"
                        display: { material: AIR }
                  B: { display: { material: ARROW }, actions: ["scroll: bottom"] }
                  N: { display: { material: ARROW }, actions: ["scroll: +2147483647"] }
                """));
        List<Entry> asyncBacking = new ArrayList<>();
        for (int i = 1; i <= 8; i++) asyncBacking.add(Entry.of(null, Map.of("log.name", "a_" + i)));
        ViewDataSource asyncSource = ViewDataSource.async((ctx, off, lim) -> {
            int end = Math.min(asyncBacking.size(), off + lim);
            List<Entry> slice = off < end ? List.copyOf(asyncBacking.subList(off, end)) : List.of();
            return CompletableFuture.completedFuture(new PageResult(slice, asyncBacking.size(), asyncBacking.size()));
        });
        TestBridge asyncBridge = new TestBridge();
        ContainerSession asyncSession = ContainerView.of(asyncScrollTpl).source("logs", asyncSource).openWithBridge(alice, asyncBridge);
        assertNotNull(asyncSession);
        asyncBridge.click(5, MenuClick.Action.LEFT); // +2147483647 -> clamped to maxOffset=4, never negative
        assertEquals(4, asyncSession.scrollOffsetOf("logs"));
        assertEquals("a_5", asyncBridge.slotName(0));
        asyncBacking.subList(3, asyncBacking.size()).clear(); // shrink below window size -> offset must re-clamp to 0 & refetch
        asyncSession.refresh();
        assertEquals(0, asyncSession.scrollOffsetOf("logs"));
        assertEquals("a_1", asyncBridge.slotName(0));
        assertEquals("A off=0/0 1-3/3", asyncBridge.currentTitle());
    }

    @Test
    void whenSwitchDispatchesLiveContainerClicks() {
        ContainerTemplate tpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: switch_live
                layout: ["A########"]
                icons:
                  "#": { display: { material: STONE } }
                  A:
                    display: { material: COMPASS, name: "Switch" }
                    actions:
                      - when: "{click.type}"
                        cases:
                          LEFT, SHIFT_LEFT:
                            - "player: cmd left"
                          RIGHT:
                            - "console: cmd right"
                        default:
                          - "message: other-{click.type}"
                """));
        Player alice = stubPlayer("Alice", Set.of());
        TestBridge bridge = new TestBridge();
        ContainerSession session = ContainerView.of(tpl).openWithBridge(alice, bridge);
        assertNotNull(session);

        bridge.click(0, MenuClick.Action.LEFT);
        bridge.click(0, MenuClick.Action.SHIFT_LEFT);
        bridge.click(0, MenuClick.Action.RIGHT);
        bridge.click(0, MenuClick.Action.MIDDLE);

        assertEquals(List.of("cmd left", "cmd left"), bridge.playerCommands);
        assertEquals(List.of("cmd right"), bridge.consoleCommands);
        assertEquals(List.of("other-MIDDLE"), bridge.messages);
    }

    @Test
    void viewCatalogCustomPermissionCheckerOverridesViewerPermissionWithoutDoubleChecking() {
        ContainerTemplate tpl = ContainerTemplate.parse(YamlLoader.parseString("""
                id: vip_vault
                title: "VIP {arg.tier} {profile.name}"
                options:
                  permission: "vip.vault"
                layout: ["#########"]
                icons:
                  "#": { display: { material: GOLD_INGOT } }
                """));
        Player alice = stubPlayer("Alice", Set.of());
        TestBridge bridge = new TestBridge();
        ViewCatalog catalog = new ViewCatalog("shop");
        catalog.register("vip", tpl, req -> {
            var name = TextParams.ofComponents(Map.of("profile.name", Component.text("Alice")));
            ContainerView view = ContainerView.from(req.withParams(name));
            return view.openWithBridge(req.viewer(), bridge) != null;
        });

        AtomicInteger checks = new AtomicInteger();
        assertTrue(catalog.open(alice, "vip", null, Map.of("tier", "gold"), TextParams.EMPTY, perm -> {
            checks.incrementAndGet();
            return "vip.vault".equals(perm);
        }));
        assertEquals(1, checks.get());
        assertEquals("VIP gold Alice", bridge.currentTitle());

        assertFalse(catalog.open(alice, "vip", null, Map.of("tier", "silver"), TextParams.EMPTY, perm -> {
            checks.incrementAndGet();
            return false;
        }));
        assertEquals(2, checks.get());
        assertFalse(catalog.open(alice, "vip", null, Map.of()));
    }

    private static Player stubPlayer(String name, Set<String> perms) {
        UUID uid = UUID.randomUUID();
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> uid;
                    case "getName" -> name;
                    case "hasPermission" -> perms.contains(String.valueOf(a[0]));
                    case "isOnline" -> true;
                    case "equals" -> p == a[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private static final class TestBridge implements ViewBridge {
        final List<String> playerCommands = new ArrayList<>();
        final List<String> consoleCommands = new ArrayList<>();
        final List<String> messages = new ArrayList<>();
        final List<String> actionBars = new ArrayList<>();
        final List<String> titles = new ArrayList<>();
        final List<String> sounds = new ArrayList<>();
        final List<Runnable> deferred = new ArrayList<>();
        final List<Runnable> delayed = new ArrayList<>();
        final Map<Character, Integer> renderCounts = new HashMap<>();
        @Nullable Consumer<String> commandHook;
        @Nullable Consumer<String> pendingPromptSubmit;
        @Nullable Runnable pendingPromptCancel;
        @Nullable Runnable pendingConfirmOk;
        @Nullable Runnable pendingConfirmCancel;
        int closeDialogCalls;
        long nowNanos = 1_000_000_000L;
        @Nullable TestSession activeSession;
        @Nullable Runnable activeOnClose;

        @Override
        public MenuSession open(Player viewer, MenuScreen screen, Runnable onClose) {
            TestSession prev = activeSession;
            Runnable prevClose = activeOnClose;
            if (prev != null && !prev.closed) {
                prev.closed = true;
                if (prevClose != null) prevClose.run();
            }
            TestSession next = new TestSession(viewer, screen.size(), plain(screen.title()));
            activeSession = next;
            activeOnClose = onClose;
            return next;
        }

        @Override
        public @Nullable ItemStack renderItem(
                ItemSpec spec, @Nullable Entry entry, @Nullable ItemRegistry items,
                @Nullable PlaceholderService placeholders, Player viewer, TextParams params
        ) {
            if (spec.isAir()) return null;
            String symStr = params.string("slot.symbol");
            if (symStr != null && !symStr.isEmpty()) renderCounts.merge(symStr.charAt(0), 1, Integer::sum);
            Component name = spec.text().resolveName(placeholders, viewer, params);
            List<Component> lore = spec.text().resolveLore(placeholders, viewer, params);
            return new TestItem(spec.material(), name != null ? name : Component.text(spec.material().name()), lore != null ? lore : List.of());
        }

        @Override public void runPlayerCommand(Player viewer, String cmd) { playerCommands.add(cmd); if (commandHook != null) commandHook.accept(cmd); }
        @Override public void runConsoleCommand(String cmd) { consoleCommands.add(cmd); }
        @Override public void runOnEntity(Player viewer, Runnable task) { task.run(); }
        @Override public void deferOnEntity(Player viewer, Runnable task) { deferred.add(task); }
        @Override public void runOnEntityDelayed(Player viewer, long ticks, Runnable task) { delayed.add(task); }
        @Override public void showPrompt(Player v, Component t, Component l, String init, int max, Consumer<String> ok, Runnable cancel) {
            pendingPromptSubmit = ok; pendingPromptCancel = cancel;
        }
        @Override public void showConfirm(Player v, Component t, Component b, Component okL, Component cL, Runnable ok, Runnable cancel) {
            pendingConfirmOk = ok; pendingConfirmCancel = cancel;
        }
        @Override public void closeDialog(Player viewer) { closeDialogCalls++; }
        @Override public net.kyori.adventure.text.event.ClickEvent<?> createCallbackClick(Consumer<Player> h, java.time.Duration d) {
            return net.kyori.adventure.text.event.ClickEvent.runCommand("/__test_callback");
        }
        @Override public void sendMessage(Player viewer, Component msg) { messages.add(plain(msg)); }
        @Override public void sendActionBar(Player viewer, Component msg) { actionBars.add(plain(msg)); }
        @Override public void showTitle(Player viewer, Component t, Component sub, int in, int stay, int out) {
            titles.add(plain(t) + "|" + plain(sub) + "|" + in + "|" + stay + "|" + out);
        }
        @Override public void playSound(Player viewer, Key key, float vol, float pitch) { sounds.add(key.asString() + ":" + vol + ":" + pitch); }
        @Override public long nanoTime() { return nowNanos; }
        @Override public boolean isOnline(Player viewer) { return viewer.isOnline(); }

        void advanceMillis(long ms) { nowNanos += ms * 1_000_000L; }
        void flushDeferred() { List<Runnable> copy = List.copyOf(deferred); deferred.clear(); copy.forEach(Runnable::run); }
        void runNextDelayed() { if (!delayed.isEmpty()) delayed.removeFirst().run(); }
        void simulateEscClose() {
            if (activeSession != null) {
                activeSession.closed = true;
            }
            if (activeOnClose != null) {
                activeOnClose.run();
            }
        }
        String currentTitle() { return activeSession != null ? activeSession.title : ""; }
        int renderCount(char sym) { return renderCounts.getOrDefault(sym, 0); }
        @Nullable String slotName(int slot) {
            if (activeSession == null || !(activeSession.items[slot] instanceof TestItem ti)) return null;
            return plain(ti.customName);
        }
        void click(int slot, MenuClick.Action action) { click(slot, action, -1); }
        void click(int slot, MenuClick.Action action, int hotbar) {
            assertNotNull(activeSession);
            Consumer<MenuClick> handler = activeSession.handlers.get(slot);
            assertNotNull(handler, "No click handler at slot " + slot);
            handler.accept(new MenuClick(activeSession.viewer, activeSession, slot, action, hotbar, true));
        }

        private static String plain(Component c) { return PlainTextComponentSerializer.plainText().serialize(c); }
    }

    private static final class TestSession implements MenuSession {
        final Player viewer;
        final @Nullable ItemStack[] items;
        final Map<Integer, Consumer<MenuClick>> handlers = new HashMap<>();
        String title;
        boolean closed;

        TestSession(Player viewer, int size, String title) {
            this.viewer = viewer; this.items = new ItemStack[size]; this.title = title;
        }

        @Override public Player viewer() { return viewer; }
        @Override public int size() { return items.length; }
        @Override public boolean isClosed() { return closed; }
        @Override public void updateSlot(int slot, @Nullable ItemStack item) { items[slot] = item; }
        @Override public void setSlot(int slot, @Nullable ItemStack item, @Nullable Consumer<MenuClick> onClick) {
            items[slot] = item;
            if (onClick != null) handlers.put(slot, onClick); else handlers.remove(slot);
        }
        @Override public void setAsyncSlot(int slot, @Nullable ItemStack p, CompletableFuture<@Nullable ItemStack> f, @Nullable Consumer<MenuClick> c) { setSlot(slot, p, c); }
        @Override public void invalidateAsyncSlot(int slot) {}
        @Override public void invalidateAllAsyncSlots() {}
        @Override public void runSlotGuarded(int slot, @Nullable ItemStack o, CompletableFuture<?> t, @Nullable ItemStack r) {}
        @Override public void updateTitle(Component newTitle) { title = PlainTextComponentSerializer.plainText().serialize(newTitle); }
        @Override public @Nullable ItemStack stagingItem(int slot) { return null; }
        @Override public List<ItemStack> drainStagingItems() { return List.of(); }
        @Override public void broadcastChanges() {}
        @Override public void close() { closed = true; }
    }

    private static final class TestItem extends ItemStack {
        private final Material material;
        final Component customName;
        final List<Component> lore;

        TestItem(Material material, Component customName, List<Component> lore) {
            super(); this.material = material; this.customName = customName; this.lore = List.copyOf(lore);
        }

        @Override public Material getType() { return material; }
        @Override public boolean isEmpty() { return false; }
        @Override public int getAmount() { return 1; }
        @Override public String translationKey() { return "item.minecraft." + material.name().toLowerCase(); }

        @Override
        @SuppressWarnings("unchecked")
        public <T> @Nullable T getData(DataComponentType.Valued<T> type) {
            if (type == DataComponentTypes.CUSTOM_NAME) return (T) customName;
            if (type == DataComponentTypes.LORE) return (T) stubLore(lore);
            return null;
        }

        private static ItemLore stubLore(List<Component> lines) {
            return (ItemLore) Proxy.newProxyInstance(ItemLore.class.getClassLoader(), new Class<?>[]{ItemLore.class},
                    (p, m, a) -> ("lines".equals(m.getName()) || "styledLines".equals(m.getName())) ? lines : null);
        }
    }
}
