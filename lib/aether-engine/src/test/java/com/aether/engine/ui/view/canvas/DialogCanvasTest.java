package com.aether.engine.ui.view.canvas;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoadOptions;
import com.aether.core.config.YamlLoader;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.engine.item.ItemRegistry;
import com.aether.engine.item.ItemSpec;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.engine.text.PlaceholderService;
import com.aether.engine.text.TextParams;
import com.aether.engine.ui.menu.MenuScreen;
import com.aether.engine.ui.menu.MenuSession;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.canvas.CanvasElements.AlignInput;
import com.aether.engine.ui.view.canvas.CanvasElements.CanvasLayout;
import com.aether.engine.ui.view.canvas.CanvasProviders.EmojiEntry;
import com.aether.engine.ui.view.canvas.CanvasProviders.EmojiProvider;
import com.aether.engine.ui.view.canvas.CanvasProviders.Glyph;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.engine.ui.view.core.ViewTemplate;
import com.aether.engine.ui.view.dialog.DialogElements.BodyDisplay;
import com.aether.engine.ui.view.dialog.DialogTemplate;
import com.aether.engine.ui.view.dialog.DialogView;
import com.aether.engine.ui.view.internal.ViewBridge;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ObjectComponent;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TextReplacementConfig;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.ShadowColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.object.PlayerHeadObjectContents;
import net.kyori.adventure.text.object.SpriteObjectContents;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DialogCanvasTest {

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void alignInputGeometryComputesAsymmetricPaddingAndValidatesViewportLimit() {
        // Right-aligned input [144..440] on 440px canvas -> center=292, P_L=0, P_R=144, total=584
        AlignInput rightAligned = new AlignInput(144, 296);
        assertEquals(0, rightAligned.leftPadding(440));
        assertEquals(144, rightAligned.rightPadding(440));
        assertEquals(584, rightAligned.totalWidth(440));

        // Left-aligned input [0..200] on 440px canvas -> center=100, P_L=240, P_R=0, total=680
        AlignInput leftAligned = new AlignInput(0, 200);
        assertEquals(240, leftAligned.leftPadding(440));
        assertEquals(0, leftAligned.rightPadding(440));
        assertEquals(680, leftAligned.totalWidth(440));

        // Centered input [70..370] on 440px canvas -> P_L=0, P_R=0, total=440
        AlignInput centered = new AlignInput(70, 300);
        assertEquals(0, centered.leftPadding(440));
        assertEquals(0, centered.rightPadding(440));
        assertEquals(440, centered.totalWidth(440));

        // Compile-time guard rejects align-input whose padded width exceeds 1016
        ConfigDiagnostics overflowDiag = new ConfigDiagnostics();
        ViewTemplates.codec().decode(YamlLoader.parseString("overflow.yml", """
                id: overflow
                mode: dialog
                title: "Overflow"
                body:
                  stage:
                    type: canvas
                    display:
                      width: 900
                      height: 120
                      align-input: { x: 700, width: 100 }
                      elements: {}
                buttons:
                  ok: { display: { label: "OK" } }
                """, YamlLoadOptions.DEFAULT, overflowDiag), overflowDiag);
        assertTrue(overflowDiag.hasErrors());
        assertTrue(overflowDiag.formatReport().contains("1016"));
    }

    @Test
    void pixelWidthMetricsWrapsEnglishByWordCjkByCharAndHonorsLiveAndYamlOverrides(@TempDir Path tempDir) throws Exception {
        PixelWidthMetrics metrics = new PixelWidthMetrics();

        // English wraps on word boundary ("Hello" + "world") instead of cutting "wor|ld"
        List<String> enLines = metrics.wrapPlain("Hello world", 42);
        assertEquals(List.of("Hello", "world"), enLines);

        // CJK wraps cleanly per character (each CJK char = 9px -> limit 18px fits 2 chars per line)
        List<String> cjkLines = metrics.wrapPlain("一起挖矿吗", 18);
        assertEquals(List.of("一起", "挖矿", "吗"), cjkLines);

        // Explicit newline always splits
        assertEquals(List.of("A", "B"), metrics.wrapPlain("A\nB", 200));

        // Live FontMetricsProvider overrides built-in widths
        metrics.setLiveProvider(cp -> cp == 'A' ? 12.0F : 0.0F);
        assertEquals(12, metrics.charWidth('A'));
        assertEquals(6, metrics.charWidth('B'));

        // Optional glyph-widths.yml takes priority over live provider
        Path widthsFile = tempDir.resolve("glyph-widths.yml");
        Files.writeString(widthsFile, """
                widths:
                  A: 15
                  "U+E901": 20
                """);
        metrics.reloadOverridesYaml(widthsFile);
        assertEquals(15, metrics.charWidth('A'));
        assertEquals(20, metrics.charWidth(0xE901));
    }

    @Test
    void canvasPackAssetsWritesDeterministicallyAndDeduplicatesBySha256(@TempDir Path tempDir) {
        Path packDir = tempDir.resolve("canvas-pack");
        CanvasPackAssets assets = new CanvasPackAssets(SpaceFont.DEFAULT_NAMESPACE, 32, packDir);

        assertTrue(assets.ensureWrittenToDisk());
        assertTrue(Files.isRegularFile(packDir.resolve("pack.mcmeta")));
        assertTrue(Files.isRegularFile(packDir.resolve("assets/aether_dialog/font/space.json")));
        assertTrue(Files.isRegularFile(packDir.resolve("assets/aether_dialog/font/t0.json")));
        assertTrue(Files.isRegularFile(packDir.resolve("assets/aether_dialog/font/t8.json")));
        assertTrue(Files.isRegularFile(packDir.resolve("assets/aether_dialog/font/hit0.json")));
        assertTrue(Files.isRegularFile(packDir.resolve("assets/aether_dialog/textures/font/ns_solid_9slice.png")));
        assertTrue(Files.isRegularFile(packDir.resolve("assets/aether_dialog/textures/font/ns_border_9slice.png")));
        assertTrue(Files.isRegularFile(packDir.resolve("assets/aether_dialog/textures/font/ns_glass_9slice.png")));
        assertTrue(Files.isRegularFile(packDir.resolve("assets/aether_dialog/textures/font/ns_pill_9slice.png")));
        assertTrue(Files.isRegularFile(packDir.resolve(".aether-canvas.sha256")));

        // Second sync sees matching SHA-256 fingerprint and skips disk writes
        CanvasPackAssets second = new CanvasPackAssets(SpaceFont.DEFAULT_NAMESPACE, 32, packDir);
        assertFalse(second.ensureWrittenToDisk());

        Glyph solidTopLeft = assets.resolveBuiltinGlyph("builtin/solid/top-left", 12);
        assertNotNull(solidTopLeft);
        assertEquals(Key.key("aether_dialog", "ns_solid_12"), solidTopLeft.font());
        assertEquals(8, solidTopLeft.advance());
    }

    @Test
    void endToEndCanvasCompilesViaViewTemplatesAndRendersAllElementsWithSpiTintingAndClicks() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        ViewTemplate parsed = ViewTemplates.codec().decode(YamlLoader.parseString("chat_and_shop.yml", """
                id: chat_and_shop
                mode: dialog
                title: "<aqua>Canvas Stage"
                body:
                  stage:
                    type: canvas
                    display:
                      width: 440
                      height: 225
                      align-input: { x: 144, width: 296 }
                      elements:
                        bg:
                          type: panel
                          x: 0
                          y: 0
                          width: 440
                          height: 225
                          glyph: "builtin/solid"
                          color: "#141E30"
                          border-color: "#425776"
                        friends:
                          type: list
                          source: friends
                          per-page: 4
                          x: 6
                          y: 12
                          width: 124
                          height: 120
                          row-height: 28
                          tooltip: ["<gray>Chat with {friend.name}"]
                          actions:
                            - "player: chat select {friend.id}"
                          children:
                            row_bg:
                              type: panel
                              x: 0
                              y: 0
                              width: 124
                              height: 24
                              glyph: "builtin/solid"
                              color: "#FFFFFF"
                              elements:
                                - condition: "{friend.selected}"
                                  color: "#E3F2FD"
                            avatar: { type: head, x: 4, y: 4, width: 16, height: 16, target: "{friend.name}" }
                            label: { type: text, x: 24, y: 6, width: 92, height: 10, text: "{friend.name} :smile:" }
                        messages:
                          type: bubble_list
                          source: msgs
                          per-page: 4
                          direction: bottom-up
                          x: 152
                          y: 12
                          width: 280
                          height: 80
                          row-height: 20
                          glyph: "builtin/pill"
                          color: "#F1F5F9"
                          text: "{msg.body}"
                          elements:
                            - condition: "{msg.self}"
                              align: right
                              color: "#0099FF"
                              text: "<white>{msg.body}"
                        shop_grid:
                          type: grid
                          source: products
                          per-page: 4
                          x: 152
                          y: 100
                          width: 280
                          height: 110
                          columns: 2
                          cell-width: 132
                          cell-height: 50
                          gap-x: 8
                          gap-y: 8
                          children:
                            card:
                              type: panel
                              x: 0
                              y: 0
                              width: 132
                              height: 50
                              glyph: "builtin/glass"
                              color: "#1E293B"
                            icon: { type: item, x: 6, y: 6, width: 16, height: 16, item: "{product.item}" }
                            tag: { type: badge, x: 28, y: 6, width: 80, height: 18, glyph: "builtin/pill", color: "#21674D", text: "{product.tag}" }
                            hp: { type: progress_bar, x: 6, y: 28, width: 60, height: 16, glyph: "builtin/pill", color: "#334155", border-color: "#22C55E", value: "0.75" }
                            buy:
                              type: button
                              x: 72
                              y: 26
                              width: 54
                              height: 18
                              glyph: "builtin/pill"
                              color: "#0099FF"
                              text: "Buy"
                              tooltip: ["<green>Buy {product.id}"]
                              actions: ["player: buy {product.id}"]
                buttons:
                  close_btn: { display: { label: "Close" } }
                """, YamlLoadOptions.DEFAULT, diag), diag);
        assertFalse(diag.hasErrors(), diag::formatReport);
        assertEquals(0, diag.warningCount(), diag::formatReport);
        DialogTemplate template = assertInstanceOf(DialogTemplate.class, parsed);
        assertTrue(template.sourceIds().containsAll(Set.of("friends", "msgs", "products")));
        BodyDisplay rawDisplay = template.defaultPage().bodies().get(0).branches().get(0).display();
        CanvasLayout layout = assertInstanceOf(CanvasLayout.class, rawDisplay);
        assertEquals(584, layout.totalWidth());
        // Static style expressions are pre-parsed at YAML compile time (zero runtime parsing)
        assertEquals(TextColor.color(0x141E30), layout.elements().get(0).data().style().color().staticValue());
        assertEquals(TextColor.color(0x425776), layout.elements().get(0).data().style().borderColor().staticValue());

        Plugin stubPlugin = stubPlugin();
        AtomicInteger customOffsetCalls = new AtomicInteger();
        try (CanvasService canvas = new CanvasService();
             ComponentContainer container = ComponentContainer.root("canvas-test", err -> { throw new AssertionError(err); })) {
            Registration offReg = canvas.registerOffsetProvider(px -> {
                customOffsetCalls.incrementAndGet();
                return Component.text(" ").font(Key.key("ce", "offset"));
            });
            Component smileGlyph = Component.text("\uE777").font(Key.key("ce", "emojis"));
            Registration emojiReg = canvas.registerEmojiProvider(new EmojiProvider() {
                @Override
                public Component replaceEmojis(Component input, @Nullable Player viewer) {
                    return input.replaceText(TextReplacementConfig.builder()
                            .matchLiteral(":smile:").replacement(smileGlyph).build());
                }

                @Override
                public List<EmojiEntry> availableEmojis(@Nullable Player viewer) {
                    return List.of(new EmojiEntry("ce:smile", List.of(":smile:"), "", smileGlyph));
                }
            });
            container.register(CanvasService.class, canvas);
            AetherServiceHub.install(stubPlugin, container);
            try {
                TestContext ctx = new TestContext(stubPlayer("Alice"), Map.of(
                        "friends", List.of(
                                Entry.of(null, TextParams.ofMap(Map.of("friend.id", "allen", "friend.name", "Allen", "friend.selected", "true")))
                        ),
                        "msgs", List.of(
                                Entry.of(null, TextParams.ofMap(Map.of("msg.body", "Hi", "msg.self", "false"))),
                                Entry.of(null, TextParams.ofMap(Map.of("msg.body", "Mine?", "msg.self", "true")))
                        ),
                        "products", List.of(
                                Entry.of(null, TextParams.ofMap(Map.of("product.id", "gem", "product.item", "diamond", "product.tag", "HOT")))
                        )
                ));
                var rendered = layout.render(ctx);
                assertEquals(1, rendered.size());
                assertEquals(592, rendered.get(0).width());
                Component root = rendered.get(0).contents();

                assertTrue(customOffsetCalls.get() > 0, "External OffsetProvider should have been invoked");
                List<TextComponent> leaves = collectTextLeaves(root);
                List<ObjectComponent> objects = collectObjects(root);

                // GPU white NineSlice tinting sets TextColor + ShadowColor.none()
                assertTrue(leaves.stream().anyMatch(c ->
                        TextColor.color(0x141E30).equals(c.color()) && ShadowColor.none().equals(c.shadowColor())));
                assertTrue(leaves.stream().anyMatch(c ->
                        TextColor.color(0xE3F2FD).equals(c.color()) && ShadowColor.none().equals(c.shadowColor())));
                assertTrue(leaves.stream().anyMatch(c ->
                        TextColor.color(0x0099FF).equals(c.color()) && ShadowColor.none().equals(c.shadowColor())));
                // Emoji replacement produced direct font + codepoint leaf
                assertTrue(leaves.stream().anyMatch(c ->
                        "\uE777".equals(c.content()) && Key.key("ce", "emojis").equals(c.font())));
                // Interactive click & hover events attached
                assertTrue(leaves.stream().anyMatch(c -> c.clickEvent() != null));
                assertTrue(leaves.stream().anyMatch(c -> c.hoverEvent() != null));
                // Item sprite + Player head native objects present
                assertTrue(objects.stream().anyMatch(o -> o.contents() instanceof SpriteObjectContents s
                        && Key.key("minecraft:item/diamond").equals(s.sprite())));
                assertTrue(objects.stream().anyMatch(o -> o.contents() instanceof PlayerHeadObjectContents h
                        && "Allen".equals(h.name())));
                assertTrue(ctx.clicksRecorded >= 2, "Expected friend row and buy button clicks to be bound");
            } finally {
                AetherServiceHub.uninstall(stubPlugin);
                emojiReg.close();
                offReg.close();
            }
        }
    }

    @Test
    void gridSnapOnlySkipsShiftFontsAndNineSliceCleanly() {
        ConfigDiagnostics diag = new ConfigDiagnostics();
        DialogTemplate template = DialogTemplate.parse(YamlLoader.parseString("grid_only.yml", """
                id: grid_only
                mode: dialog
                title: "Grid Only"
                body:
                  stage:
                    type: canvas
                    display:
                      width: 240
                      height: 90
                      grid-snap-only: true
                      elements:
                        box:
                          type: panel
                          x: 0
                          y: 0
                          width: 240
                          height: 45
                          glyph: "builtin/solid"
                          color: "#141E30"
                        title:
                          type: text
                          x: 8
                          y: 12
                          width: 200
                          height: 18
                          text: "Plain Grid Text"
                buttons:
                  ok: { display: { label: "OK" } }
                """, YamlLoadOptions.DEFAULT, diag), diag);
        assertFalse(diag.hasErrors(), diag::formatReport);
        assertEquals(0, diag.warningCount(), diag::formatReport);
        assertNotNull(template);

        // YamlFieldReader emits typo-aware warnings on unknown canvas keys
        ConfigDiagnostics typoDiag = new ConfigDiagnostics();
        ViewTemplates.codec().decode(YamlLoader.parseString("typo.yml", """
                id: typo
                mode: dialog
                title: "Typo"
                body:
                  stage:
                    type: canvas
                    display:
                      width: 240
                      height: 90
                      elements:
                        box:
                          type: panel
                          colro: "#FFFFFF"
                buttons:
                  ok: { display: { label: "OK" } }
                """, YamlLoadOptions.DEFAULT, typoDiag), typoDiag);
        assertFalse(typoDiag.hasErrors(), typoDiag::formatReport);
        assertTrue(typoDiag.warningCount() >= 1);
        assertTrue(typoDiag.formatReport().contains("colro"));
        CanvasLayout layout = assertInstanceOf(CanvasLayout.class,
                template.defaultPage().bodies().get(0).branches().get(0).display());
        assertTrue(layout.gridSnapOnly());

        TestContext ctx = new TestContext(stubPlayer("Dave"), Map.of());
        Component comp = CanvasRenderer.composeComponent(layout, ctx, new CanvasService());
        assertTrue(PlainTextComponentSerializer.plainText().serialize(comp).contains("Plain Grid Text"));
        // Verify zero t0..t8 or ns_solid_* shift fonts emitted under grid-snap-only
        for (TextComponent leaf : collectTextLeaves(comp)) {
            Key font = leaf.font();
            if (font != null) {
                assertFalse(font.value().startsWith("ns_solid_"));
                assertFalse(font.value().startsWith("t"));
            }
        }
    }

    private static List<TextComponent> collectTextLeaves(Component root) {
        List<TextComponent> out = new ArrayList<>();
        collectTextInto(root, out);
        return out;
    }

    private static void collectTextInto(Component node, List<TextComponent> out) {
        if (node instanceof TextComponent tc && !tc.content().isEmpty()) out.add(tc);
        for (Component child : node.children()) collectTextInto(child, out);
    }

    private static List<ObjectComponent> collectObjects(Component root) {
        List<ObjectComponent> out = new ArrayList<>();
        collectObjInto(root, out);
        return out;
    }

    private static void collectObjInto(Component node, List<ObjectComponent> out) {
        if (node instanceof ObjectComponent obj) out.add(obj);
        for (Component child : node.children()) collectObjInto(child, out);
    }

    private static Plugin stubPlugin() {
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getName" -> "CanvasTestHost";
                    case "equals" -> p == a[0];
                    case "hashCode" -> 99;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private static Player stubPlayer(String name) {
        UUID uid = UUID.randomUUID();
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> uid;
                    case "getName" -> name;
                    case "locale" -> Locale.UK;
                    case "hasPermission" -> true;
                    case "isOnline" -> true;
                    case "equals" -> p == a[0];
                    case "hashCode" -> uid.hashCode();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
    }

    private static final class TestContext implements com.aether.engine.ui.view.dialog.DialogElements.BodyRenderContext {
        private final Player viewer;
        private final Map<String, List<Entry>> sources;
        private final TextParams params;
        int clicksRecorded;

        TestContext(Player viewer, Map<String, List<Entry>> sources) {
            this(viewer, sources, TextParams.EMPTY);
        }

        private TestContext(Player viewer, Map<String, List<Entry>> sources, TextParams params) {
            this.viewer = viewer;
            this.sources = sources;
            this.params = params;
        }

        @Override public Player viewer() { return viewer; }
        @Override public String menuId() { return "test"; }
        @Override public @Nullable ItemRegistry items() { return null; }
        @Override public @Nullable PlaceholderService placeholders() { return null; }

        @Override
        public boolean testCondition(com.aether.core.execution.ConditionExpr condition) {
            if (condition instanceof com.aether.core.execution.ConditionExpr.Const c) return c.value();
            if (condition instanceof com.aether.core.execution.ConditionExpr.Truthy t) {
                String raw = t.expr().raw();
                if (raw.startsWith("{") && raw.endsWith("}")) {
                    return "true".equalsIgnoreCase(params.string(raw.substring(1, raw.length() - 1)));
                }
            }
            return true;
        }

        @Override
        public Component renderText(com.aether.engine.text.CompiledRichText text) {
            return text.render(null, viewer, viewer, params);
        }

        @Override
        public List<Component> renderLines(List<com.aether.engine.text.CompiledRichText> lines) {
            return com.aether.engine.text.CompiledRichText.renderLines(lines, null, viewer, viewer, params);
        }

        @Override
        public String renderPlain(com.aether.engine.text.CompiledRichText text) {
            return text.renderPlain(null, viewer, viewer, params);
        }

        @Override public @Nullable ItemStack renderItem(ItemSpec spec) { return null; }
        @Override public @Nullable Component resolveParamComponent(String key) { return params.component(key); }
        @Override public @Nullable String resolveParamString(String key) { return params.string(key); }
        @Override public List<Entry> sourceEntries(String sourceId) { return sources.getOrDefault(sourceId, List.of()); }
        @Override public int sourceWindowOffset(String sourceId) { return 0; }

        @Override
        public com.aether.engine.ui.view.dialog.DialogElements.BodyRenderContext withRow(
                String sourceId, Entry entry, int index, int count, int globalIndex
        ) {
            TestContext child = new TestContext(viewer, sources, entry.params());
            return new com.aether.engine.ui.view.dialog.DialogElements.BodyRenderContext() {
                @Override public Player viewer() { return child.viewer(); }
                @Override public String menuId() { return child.menuId(); }
                @Override public @Nullable ItemRegistry items() { return child.items(); }
                @Override public @Nullable PlaceholderService placeholders() { return child.placeholders(); }
                @Override public boolean testCondition(com.aether.core.execution.ConditionExpr c) { return child.testCondition(c); }
                @Override public Component renderText(com.aether.engine.text.CompiledRichText t) { return child.renderText(t); }
                @Override public List<Component> renderLines(List<com.aether.engine.text.CompiledRichText> l) { return child.renderLines(l); }
                @Override public String renderPlain(com.aether.engine.text.CompiledRichText t) { return child.renderPlain(t); }
                @Override public @Nullable ItemStack renderItem(ItemSpec s) { return child.renderItem(s); }
                @Override public @Nullable Component resolveParamComponent(String k) { return child.resolveParamComponent(k); }
                @Override public @Nullable String resolveParamString(String k) { return child.resolveParamString(k); }
                @Override public List<Entry> sourceEntries(String id) { return child.sourceEntries(id); }
                @Override public int sourceWindowOffset(String id) { return child.sourceWindowOffset(id); }
                @Override public com.aether.engine.ui.view.dialog.DialogElements.BodyRenderContext withRow(
                        String sid, Entry e, int idx, int cnt, int gIdx
                ) { return child.withRow(sid, e, idx, cnt, gIdx); }

                @Override
                public @Nullable ClickEvent<?> clickEvent(com.aether.engine.ui.view.dialog.DialogElements.ButtonAction action) {
                    return TestContext.this.clickEvent(action);
                }
            };
        }

        @Override
        public @Nullable ClickEvent<?> clickEvent(com.aether.engine.ui.view.dialog.DialogElements.ButtonAction action) {
            if (action.isEmpty()) return null;
            clicksRecorded++;
            return ClickEvent.runCommand("/__canvas_click_" + clicksRecorded);
        }
    }
}
