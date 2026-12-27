package com.aether.engine.ui.view.dialog;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlNode;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.text.CompiledRichText;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.core.UiAction;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.dialog.DialogElements.BodyRenderContext;
import com.aether.engine.ui.view.dialog.DialogElements.BodySourceWindow;
import com.aether.engine.ui.view.dialog.DialogElements.ButtonAction;
import com.aether.engine.ui.view.dialog.DialogElements.CustomBodyDisplay;
import com.aether.engine.ui.view.dialog.DialogElements.NativeActionKind;
import com.aether.engine.ui.view.dialog.DialogElements.RenderedBody;
import com.aether.engine.ui.view.dialog.DialogFrame.ItemBodyEntry;
import com.aether.engine.ui.view.dialog.DialogFrame.TextBodyEntry;
import com.aether.engine.ui.view.internal.ViewBridge;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DialogClickableBodyTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void plainMessageBodySupportsTooltipStaticClickAndServerRedrawWithoutClosing() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        DialogTemplate template = DialogTemplate.parse(YamlLoader.parseString("clickable_plain.yml", """
                id: clickable_plain
                mode: dialog
                title: "<gold>Count: {var.clicks:-0}"
                after-action: close
                options:
                  min-click-delay: 50
                body:
                  increment:
                    type: plain_message
                    display:
                      contents: ["<green>Click to add (now {var.clicks:-0})"]
                      width: 240
                      tooltip: ["<gray>Adds one without closing"]
                    actions:
                      - "player: bump {var.clicks:-0}"
                      - "inc: clicks 1"
                      - "refresh"
                  docs:
                    type: plain_message
                    display:
                      contents: ["<aqua>Open Docs"]
                      tooltip: ["<gray>Browser link"]
                    actions:
                      - "url: https://example.com/docs"
                buttons:
                  done:
                    display: { label: "Done" }
                """, YamlLoadOptions.DEFAULT, diag), diag);
        assertFalse(diag.hasErrors(), diag::formatReport);
        assertNotNull(template);

        TestBridge bridge = new TestBridge();
        Player viewer = stubPlayer("Alice", Set.of());
        DialogSession session = DialogView.of(template)
                .openWithBridge(viewer, bridge, bridge::showDialogFrame);
        assertNotNull(session);

        DialogFrame first = bridge.requireFrame();
        assertEquals(2, first.bodies().size());
        TextBodyEntry inc = assertInstanceOf(TextBodyEntry.class, first.bodies().get(0));
        assertEquals("Click to add (now 0)", plain(inc.contents()));
        assertEquals(240, inc.width());
        assertNotNull(inc.tooltip());
        assertEquals("Adds one without closing", plain(inc.tooltip()));
        assertNotNull(inc.serverClick());
        assertNull(inc.nativeClick());

        TextBodyEntry docs = assertInstanceOf(TextBodyEntry.class, first.bodies().get(1));
        assertNotNull(docs.nativeClick());
        assertEquals(NativeActionKind.URL, docs.nativeClick().kind());
        assertEquals("https://example.com/docs", docs.nativeClick().value());
        assertNull(docs.serverClick());

        // Clicking body executes server action and redraws seamlessly without closing despite after-action: close
        inc.serverClick().accept(viewer);
        assertFalse(session.isClosed());
        assertEquals(0, bridge.closeDialogCalls);
        assertEquals(List.of("bump 0"), bridge.playerCommands);
        assertEquals("Count: 1", plain(bridge.requireFrame().title()));

        // Min-click-delay throttles immediate repeat clicks
        TextBodyEntry inc2 = assertInstanceOf(TextBodyEntry.class, bridge.requireFrame().bodies().get(0));
        assertNotNull(inc2.serverClick());
        inc2.serverClick().accept(viewer);
        assertEquals(1, bridge.playerCommands.size());

        // Advancing beyond min-click-delay allows click again; stale frame epoch is ignored
        bridge.advanceMillis(60);
        inc.serverClick().accept(viewer);
        assertEquals(1, bridge.playerCommands.size());
        inc2.serverClick().accept(viewer);
        assertEquals(2, bridge.playerCommands.size());
    }

    @Test
    void itemActionListSupportsImplicitPrototypeFallbackDescriptionAndBranchActionClearing() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        DialogTemplate template = DialogTemplate.parse(YamlLoader.parseString("shop_list.yml", """
                id: shop_list
                mode: dialog
                title: "<gold>Crop Shop"
                body:
                  product_row:
                    type: item
                    source: products
                    per-page: 4
                    display:
                      tooltip: ["<yellow>Click to trade {product.id}"]
                    actions:
                      - "player: shop buy {product.id}"
                    body:
                      - condition: "!{slot.has_item}"
                        type: plain_message
                        display: { contents: ["<gray>No products available"] }
                        actions: []
                      - condition: "{product.sold_out}"
                        display:
                          item:
                            lore: ["<red>Sold Out"]
                          description:
                            contents: "<red>{product.label} (Sold Out)"
                            width: 220
                        actions: []
                buttons:
                  close_btn:
                    display: { label: "Close" }
                """, YamlLoadOptions.DEFAULT, diag), diag);
        assertFalse(diag.hasErrors(), diag::formatReport);
        assertNotNull(template);

        List<Entry> entries = new ArrayList<>();
        entries.add(Entry.of(new StubItem(Material.WHEAT), TextParams.ofMap(Map.of(
                "product.id", "wheat", "product.label", "Golden Wheat", "product.sold_out", "false"
        ))));
        entries.add(Entry.of(new StubItem(Material.CARROT), TextParams.ofMap(Map.of(
                "product.id", "carrot", "product.label", "Sweet Carrot", "product.sold_out", "true"
        ))));

        TestBridge bridge = new TestBridge();
        Player viewer = stubPlayer("Bob", Set.of());
        DialogSession session = DialogView.of(template)
                .source("products", ViewDataSource.sync(ctx -> List.copyOf(entries)))
                .openWithBridge(viewer, bridge, bridge::showDialogFrame);
        assertNotNull(session);

        DialogFrame frame = bridge.requireFrame();
        assertEquals(2, frame.bodies().size());

        // Row 0: omitted item: & description: -> prototype item + fallback clickable description with tooltip
        ItemBodyEntry wheatRow = assertInstanceOf(ItemBodyEntry.class, frame.bodies().get(0));
        assertEquals(Material.WHEAT, wheatRow.item().getType());
        assertNotNull(wheatRow.description());
        var fallbackLabel = assertInstanceOf(net.kyori.adventure.text.TranslatableComponent.class, wheatRow.description().contents());
        assertEquals("item.minecraft.wheat", fallbackLabel.key());
        assertNotNull(wheatRow.description().tooltip());
        assertEquals("Click to trade wheat", plain(wheatRow.description().tooltip()));
        assertNotNull(wheatRow.description().serverClick());
        wheatRow.description().serverClick().accept(viewer);
        assertEquals(List.of("shop buy wheat"), bridge.playerCommands);

        // Row 1: sold_out branch explicitly clears actions via actions: [] and keeps implicit base prototype
        ItemBodyEntry carrotRow = assertInstanceOf(ItemBodyEntry.class, frame.bodies().get(1));
        assertEquals(Material.CARROT, carrotRow.item().getType());
        assertNotNull(carrotRow.description());
        assertEquals("Sweet Carrot (Sold Out)", plain(carrotRow.description().contents()));
        assertEquals(220, carrotRow.description().width());
        assertNull(carrotRow.description().serverClick());

        // Empty source triggers !{slot.has_item} plain_message branch with no inherited action
        entries.clear();
        session.refresh();
        DialogFrame emptyFrame = bridge.requireFrame();
        assertEquals(1, emptyFrame.bodies().size());
        TextBodyEntry emptyEntry = assertInstanceOf(TextBodyEntry.class, emptyFrame.bodies().get(0));
        assertEquals("No products available", plain(emptyEntry.contents()));
        assertNull(emptyEntry.serverClick());
    }

    @Test
    void compileDiagnosticsRejectCommandTemplateWarnOnInputAndCollectOpenTargets() {
        ConfigDiagnostics badDiag = new ConfigDiagnostics();
        DialogTemplate.parse(YamlLoader.parseString("bad_body.yml", """
                id: bad_body
                mode: dialog
                title: "Bad"
                body:
                  macro_body:
                    type: plain_message
                    display: { contents: ["Macro"] }
                    actions:
                      - "command_template: /say $(msg)"
                buttons:
                  ok:
                    display: { label: "OK" }
                """, YamlLoadOptions.DEFAULT, badDiag), badDiag);
        assertTrue(badDiag.hasErrors());
        assertTrue(badDiag.formatReport().contains("command_template"));

        ConfigDiagnostics warnDiag = new ConfigDiagnostics();
        DialogTemplate warned = DialogTemplate.parse(YamlLoader.parseString("warn_body.yml", """
                id: warn_body
                mode: dialog
                title: "Warn"
                body:
                  link_body:
                    type: plain_message
                    display: { contents: ["Go"] }
                    actions:
                      - "player: say {input.note}"
                      - "open: product_trade"
                buttons:
                  ok:
                    display: { label: "OK" }
                """, YamlLoadOptions.DEFAULT, warnDiag), warnDiag);
        assertFalse(warnDiag.hasErrors(), warnDiag::formatReport);
        assertNotNull(warned);
        assertTrue(warnDiag.warningCount() >= 1);
        assertTrue(warnDiag.formatReport().contains("{input.*}"));
        List<UiAction.OpenView> opens = new ArrayList<>();
        warned.collectOpenActions(opens);
        assertTrue(opens.stream().anyMatch(o -> "product_trade".equals(o.targetId().raw())));
    }

    @Test
    void customBodyDisplayRegistersIntoBodyCodecKeyAndRendersWithRowContext() {
        YamlCodec<CustomBodyDisplay> demoCodec = (YamlNode node, ConfigDiagnostics diag) -> {
            if (!(node instanceof YamlNode.Mapping m)) {
                diag.error(node.span(), node.path(), "Expected mapping");
                return null;
            }
            YamlNode srcNode = m.childAdaptive("source");
            String src = srcNode != null ? YamlCodec.STRING.decode(srcNode, diag) : "rows";
            YamlNode actNode = m.childAdaptive("actions");
            ButtonAction act = actNode != null ? DialogElements.actionCodec().decode(actNode, diag)
                    : DialogElements.ServerActions.EMPTY;
            return new DemoCustomBody(src != null ? src : "rows", act != null ? act : DialogElements.ServerActions.EMPTY);
        };

        try (Registration ignored = DialogTemplate.registerBodyCodec("demo_custom", demoCodec, "test", List.of())) {
            ConfigDiagnostics diag = new ConfigDiagnostics();
            DialogTemplate template = DialogTemplate.parse(YamlLoader.parseString("custom_body.yml", """
                    id: custom_body
                    mode: dialog
                    title: "Custom"
                    body:
                      stage:
                        type: demo_custom
                        display:
                          source: items
                          actions:
                            - "player: picked {row.id}"
                            - "open: detail_view"
                    buttons:
                      done:
                        display: { label: "Done" }
                    """, YamlLoadOptions.DEFAULT, diag), diag);
            assertFalse(diag.hasErrors(), diag::formatReport);
            assertNotNull(template);
            assertTrue(template.sourceIds().contains("items"));
            List<UiAction.OpenView> opens = new ArrayList<>();
            template.collectOpenActions(opens);
            assertTrue(opens.stream().anyMatch(o -> "detail_view".equals(o.targetId().raw())));

            TestBridge bridge = new TestBridge();
            Player viewer = stubPlayer("Carol", Set.of());
            DialogSession session = DialogView.of(template)
                    .source("items", ViewDataSource.sync(ctx -> List.of(
                            Entry.of(null, TextParams.ofMap(Map.of("row.id", "alpha"))),
                            Entry.of(null, TextParams.ofMap(Map.of("row.id", "beta")))
                    )))
                    .openWithBridge(viewer, bridge, bridge::showDialogFrame);
            assertNotNull(session);
            DialogFrame frame = bridge.requireFrame();
            assertEquals(2, frame.bodies().size());
            assertEquals("alpha", plain(assertInstanceOf(TextBodyEntry.class, frame.bodies().get(0)).contents()));
            assertEquals("beta", plain(assertInstanceOf(TextBodyEntry.class, frame.bodies().get(1)).contents()));
            assertEquals(2, bridge.callbackClicks.size());
            bridge.callbackClicks.get(1).accept(viewer);
            assertEquals(List.of("picked beta"), bridge.playerCommands);
        }
    }

    private record DemoCustomBody(String sourceId, ButtonAction action) implements CustomBodyDisplay {
        @Override
        public void collectSourceWindows(Consumer<BodySourceWindow> out) {
            out.accept(new BodySourceWindow(sourceId, 5, 1));
        }

        @Override
        public void collectActions(Consumer<ButtonAction> out) {
            out.accept(action);
        }

        @Override
        public List<RenderedBody> render(BodyRenderContext ctx) {
            List<Entry> entries = ctx.sourceEntries(sourceId);
            int offset = ctx.sourceWindowOffset(sourceId);
            List<RenderedBody> out = new ArrayList<>(entries.size());
            for (int i = 0, n = entries.size(); i < n; i++) {
                BodyRenderContext rowCtx = ctx.withRow(sourceId, entries.get(i), i, n, offset + i);
                Component label = rowCtx.renderText(CompiledRichText.compile("{row.id}"));
                ClickEvent<?> ce = rowCtx.clickEvent(action);
                if (ce != null) label = label.clickEvent(ce);
                out.add(new RenderedBody(label, 200));
            }
            return out;
        }
    }

    private static String plain(Component c) {
        return PlainTextComponentSerializer.plainText().serialize(c);
    }

    private static Player stubPlayer(String name, Set<String> perms) {
        UUID uid = UUID.randomUUID();
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> uid;
                    case "getName" -> name;
                    case "locale" -> Locale.UK;
                    case "hasPermission" -> perms.contains(String.valueOf(a[0]));
                    case "isOnline" -> true;
                    case "equals" -> p == a[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private static final class TestBridge implements ViewBridge {
        final List<String> playerCommands = new ArrayList<>();
        final List<Consumer<Player>> callbackClicks = new ArrayList<>();
        int closeDialogCalls;
        long nowNanos = 1_000_000_000L;
        @Nullable DialogFrame currentFrame;

        @Override public MenuSession open(Player v, MenuScreen s, Runnable onClose) { throw new UnsupportedOperationException(); }

        @Override
        public @Nullable ItemStack renderItem(
                ItemSpec spec, @Nullable Entry entry, @Nullable ItemRegistry items,
                @Nullable PlaceholderService ph, Player viewer, TextParams params
        ) {
            if (!spec.explicitBase() && entry != null && entry.prototype() != null) return entry.prototype();
            if (spec.isAir()) return null;
            return new StubItem(spec.material());
        }

        @Override public void runPlayerCommand(Player v, String cmd) { playerCommands.add(cmd); }
        @Override public void runConsoleCommand(String cmd) {}
        @Override public void runOnEntity(Player v, Runnable task) { task.run(); }
        @Override public void deferOnEntity(Player v, Runnable task) { task.run(); }
        @Override public void runOnEntityDelayed(Player v, long ticks, Runnable task) { task.run(); }
        @Override public void showPrompt(Player v, Component t, Component l, String i, int m, Consumer<String> ok, Runnable c) {}
        @Override public void showConfirm(Player v, Component t, Component b, Component okL, Component cL, Runnable ok, Runnable c) {}
        void showDialogFrame(Player viewer, DialogFrame frame) { this.currentFrame = frame; }
        @Override public void closeDialog(Player viewer) { closeDialogCalls++; }
        @Override public ClickEvent<?> createCallbackClick(Consumer<Player> h, Duration d) {
            callbackClicks.add(h);
            return ClickEvent.runCommand("/__cb_" + callbackClicks.size());
        }
        @Override public void sendMessage(Player v, Component msg) {}
        @Override public void sendActionBar(Player v, Component msg) {}
        @Override public void showTitle(Player v, Component t, Component s, int in, int stay, int out) {}
        @Override public void playSound(Player v, Key key, float vol, float pitch) {}
        @Override public long nanoTime() { return nowNanos; }
        @Override public boolean isOnline(Player viewer) { return viewer.isOnline(); }
        void advanceMillis(long ms) { nowNanos += ms * 1_000_000L; }

        DialogFrame requireFrame() {
            assertNotNull(currentFrame);
            return currentFrame;
        }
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
        @Override public <T> @Nullable T getData(io.papermc.paper.datacomponent.DataComponentType.Valued<T> type) { return null; }
        @Override public String translationKey() { return "item.minecraft." + material.name().toLowerCase(Locale.ROOT); }
    }
}
