package com.aether.shop.app;

import com.aether.core.config.*;
import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.SafeMiniMessage;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.ViewTemplates;
import com.aether.engine.ui.view.container.ContainerTemplate;
import com.aether.shop.api.ShopSounds.Cue;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.shop.api.MarketQuote.Side;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class ShopContentTest {
    private String read(String name) throws IOException {
        try (var stream = getClass().getResourceAsStream("/" + name + ".yml")) {
            assertNotNull(stream);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static CurrencySpec currency(String code, boolean primary) {
        return new CurrencySpec(CurrencyId.of(code), Component.empty(), "-", primary ? 2 : 0,
                new CurrencySpec.Rules(0, 1000000, primary, true, 0, true));
    }

    @Test void editorRetainsCommentsInlineMapsUnicodeAndLineBreaks() throws IOException {
        var registry = new CurrencyRegistry(List.of(currency("coins", true), currency("stardust", false)));
        var text = read("products");
        var change = new AdminShopEditor.Change("amethyst", Side.BUY, "stardust", 5);
        var updated = AdminShopEditor.replace(text, change, registry);
        assertEquals(5L, ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(updated))
                .products().get("amethyst").source().buy().get("stardust"));
        for (String line : text.lines().map(String::trim).filter(l -> l.startsWith("#")).toList()) {
            assertTrue(updated.contains(line), "Missing comment: " + line);
        }
        var bad = new AdminShopEditor.Change("stone", Side.SELL, "coins", 101);
        assertThrows(IllegalArgumentException.class, () -> AdminShopEditor.replace(text, bad, registry));
        var addedCoin = AdminShopEditor.replace(text, new AdminShopEditor.Change("stone", Side.BUY, "stardust", 3), registry);
        var addedCatalog = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(addedCoin));
        assertEquals(100L, addedCatalog.products().get("stone").source().buy().get("coins"));
        assertEquals(3L, addedCatalog.products().get("stone").source().buy().get("stardust"));
        var withBraceComment = """
                # 头部中文注释
                stone:
                  item: STONE
                  pool: stone
                  initial-stock: 100
                  funding: ROUTED
                  buy: {coins: 100} # 含花括号注释 {ignore}
                  sell: {coins: 50}
                """;
        var insertedTax = AdminShopEditor.updateTax(withBraceComment, "stone", 12_500, registry);
        assertEquals(12_500, ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(insertedTax))
                .products().get("stone").taxPpm());
        var braceEdited = AdminShopEditor.replace(insertedTax, new AdminShopEditor.Change("stone", Side.BUY, "stardust", 2), registry);
        assertTrue(braceEdited.contains("头部中文注释"));
        assertEquals(2L, ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(braceEdited))
                .products().get("stone").source().buy().get("stardust"));
        var withNew = AdminShopEditor.addProduct(text,
                new AdminShopEditor.NewProduct("oak_log", "OAK_LOG", "coins", 80, 40, 512), registry);
        var catalog = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(withNew));
        assertEquals(80L, catalog.products().get("oak_log").source().buy().get("coins"));
        var taxed = AdminShopEditor.updateTax(withNew, "oak_log", 25_000, registry);
        assertEquals(25_000, ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(taxed))
                .products().get("oak_log").taxPpm());
        var removed = AdminShopEditor.removeProduct(taxed, "oak_log", registry);
        assertFalse(ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(removed)).products().containsKey("oak_log"));
        assertThrows(IllegalArgumentException.class, () -> AdminShopEditor.removeProduct(text, "stone", registry));
    }

    @Test void marketConfigCodecParsesAllTunableParameters() throws IOException {
        var options = MarketDisplay.CODEC.decodeOrThrow(YamlLoader.parseString(read("market")));
        assertEquals(5, options.display().refreshSeconds());
        assertEquals(30, options.trading().quoteTtlSeconds());
        assertEquals(36, options.trading().maxTradeStacks());
        assertEquals(1500, options.trading().lockWaitMs());
        assertTrue(options.trading().adminCreative());
        assertEquals(100, options.trading().searchMaxLength());
        assertEquals(2, options.trading().maxQuoteRetries());
        assertEquals(10, options.orders().expirePollSeconds());
        assertEquals(15, options.orders().retryBackoffMinutes());
        assertEquals(it.unimi.dsi.fastutil.ints.IntList.of(1000, 5000), options.orders().bidQuickStepsBps());
    }

    @Test void searchActionsUseCurrentDraftAndClearingDoesNotResendIt() throws IOException {
        var form = read("views/dialogs/search");
        assertTrue(form.contains("product={input.product} action=all"));
        assertTrue(form.contains("product={input.product} action=save"));
        assertTrue(form.contains("open: submit_search scope={arg.scope}']"));
    }

    @Test void formLimitsAndAdministrativeEntryPoints() {
        assertTrue(ShopForms.admin("management"));
        for (String action : List.of("reload_catalog", "edit_buy", "edit_sell", "simulate")) {
            assertTrue(ShopForms.admin(action));
            assertTrue(ShopForms.FORMS.keySet().contains(action));
        }
        for (String value : List.of("-1", "100", "0", "2147483648", "1 id=2")) {
            assertThrows(IllegalArgumentException.class, () -> ShopForms.positive(java.util.Map.of("q", value), "q", 99));
        }
        assertEquals(99, ShopForms.positive(java.util.Map.of("q", "99"), "q", 99));
    }

    @Test void formsUseDisplayedAmountsAndRespectCurrencyPrecision() {
        var coins = currency("coins", true);
        var stars = currency("stardust", false);
        assertEquals(125, ShopForms.price(Map.of("price", "1.25"), coins));
        assertEquals(2, ShopForms.price(Map.of("price", "2"), stars));
        for (String value : List.of("", "0", "-1", "2.005", "coins 10")) {
            assertThrows(IllegalArgumentException.class, () -> ShopForms.price(Map.of("price", value), coins));
        }
        assertThrows(IllegalArgumentException.class, () -> ShopForms.price(Map.of("minor", "125"), coins));
        assertThrows(IllegalArgumentException.class, () -> ShopForms.price(Map.of("price", "0.1"), stars));
    }

    @Test void quantityPickerIncludesAllCompleteBatchesWithinOneStack() throws IOException {
        var registry = new CurrencyRegistry(List.of(currency("coins", true), currency("stardust", false)));
        var catalog = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(
                read("products").replace("yield: 1", "yield: 3")));
        assertEquals(64, catalog.batches("stone", 64).cardinality());
        assertArrayEquals(new int[]{3, 6, 9, 12, 15}, catalog.batches("stone_button", 16).stream().toArray());
        assertTrue(catalog.batches("stone_button", 1).isEmpty());
        assertFalse(catalog.sellable("stone_button", 5));
        assertTrue(catalog.sellable("stone_button", 6));
    }

    @Test void basketMovesBetweenFullSellableBatchesOnly() throws IOException {
        var registry = new CurrencyRegistry(List.of(currency("coins", true), currency("stardust", false)));
        var source = read("products").replace("yield: 1", "yield: 3");
        var catalog = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(source));
        assertEquals(6, catalog.saleBatch("stone_button", 8, 0));
        assertEquals(3, catalog.saleBatch("stone_button", 8, 1));
        assertEquals(6, catalog.saleBatch("stone_button", 8, 4));
        assertEquals(0, catalog.saleBatch("stone_button", 8, 7));
        assertEquals(0, catalog.saleBatch("stone_button", 2, 0));
        assertEquals(0, catalog.saleBatch("stone", 0, 0));
        assertEquals(8, catalog.saleBatch("stone", 8, 0));
        assertEquals(2, catalog.saleBatch("stone", 8, 2));
        var alternatives = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(source + """
                    - id: compact
                      yield: 4
                      safe-sell: true
                      inputs:
                        - {any-of: [stone], count: 1}
                """));
        assertArrayEquals(new int[]{3, 4, 6, 8, 9, 12}, alternatives.batches("stone_button", 12).stream().toArray());
        assertEquals(4, alternatives.saleBatch("stone_button", 8, 4));
        assertEquals(6, alternatives.saleBatch("stone_button", 8, 5));
        assertEquals(8, alternatives.saleBatch("stone_button", 8, 0));
        var unsafe = ShopCatalog.codec(registry).decodeOrThrow(YamlLoader.parseString(source.replace("safe-sell: true", "safe-sell: false")));
        assertEquals(0, unsafe.saleBatch("stone_button", 8, 0));
    }

    @Test void soundsAreConfiguredByCueAndRejectInvalidKeysOrRanges() throws IOException {
        var source = read("sounds");
        var sounds = MarketDisplay.SOUNDS.decodeOrThrow(YamlLoader.parseString(source));
        assertEquals(java.util.EnumSet.allOf(Cue.class), sounds.keySet());
        assertNotEquals(sounds.get(Cue.SUCCESS), sounds.get(Cue.NOTICE));
        var muted = MarketDisplay.SOUNDS.decodeOrThrow(YamlLoader.parseString(source.replace("0.18", "0")));
        assertEquals(0f, muted.get(Cue.OPEN).volume());
        for (var invalid : List.of("oops: {type: ok, volume: 1, pitch: 1}", "open: {type: Bad, volume: 1, pitch: 1}",
                "open: {type: ok, volume: 2, pitch: 1}", "open: {type: ok, volume: 1, pitch: 4}")) {
            assertThrows(ConfigDiagnostics.ValidationException.class,
                    () -> MarketDisplay.SOUNDS.decodeOrThrow(YamlLoader.parseString(invalid)));
        }
    }

    @Test void allFeedbackTemplatesRenderInBothLocales(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws IOException {
        try (var scope = new ResourceScope(error -> { throw new AssertionError(error); })) {
            var bundle = new MessageBundle("shoptest", dir, path -> getClass().getResourceAsStream("/" + path), scope);
            var args = java.util.stream.IntStream.range(0, 15).mapToObj(i -> "value" + i).toArray();
            for (var locale : List.of(Locale.US, Locale.SIMPLIFIED_CHINESE)) {
                var source = YamlLoader.parseString(read("lang/" + locale.toString().toLowerCase(Locale.ROOT) + "/messages"));
                for (var key : source.keys()) {
                    var message = net.kyori.adventure.translation.GlobalTranslator.render(bundle.render(key, args), locale);
                    var plain = SafeMiniMessage.plainText(message);
                    assertFalse(plain.contains("aether.shoptest.") || plain.contains("<arg:"), key);
                    for (int i = 0; i < args.length; i++) {
                        if (source.string(key, "").contains("<arg:" + i + ">")) assertTrue(plain.contains("value" + i), key);
                    }
                }
            }
        }
    }

    @Test void optionalAuditFieldsHaveLocalizedValues(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        try (var scope = new ResourceScope(error -> { throw new AssertionError(error); })) {
            var bundle = new MessageBundle("audit_test", dir, path -> getClass().getResourceAsStream("/" + path), scope);
            var line = new ShopAudit.Line("audit-context", "stone", "WALLET", null, 4, null, null);
            var message = line.render(bundle);
            for (var locale : List.of(Locale.US, Locale.SIMPLIFIED_CHINESE)) {
                var plain = SafeMiniMessage.plainText(net.kyori.adventure.translation.GlobalTranslator.render(message, locale));
                assertTrue(plain.contains("stone") && plain.contains("WALLET"), plain);
                assertFalse(plain.contains("null") || plain.contains("aether.audit_test."), plain);
                assertEquals(3, plain.split(locale.equals(Locale.US) ? "None" : "无", -1).length - 1, plain);
            }
            assertNull(line.values().get(2));
        }
    }

    @Test void localizedYamlAndViewTemplatesCompileForBothLanguages() throws IOException {
        var zh = YamlLoader.parseString(read("lang/zh_cn/messages")).keys();
        for (var locale : List.of("zh_cn", "en_us")) {
            var messages = YamlLoader.parseString(read("lang/" + locale + "/messages"));
            assertEquals(zh, messages.keys());
            var keys = YamlLoader.parseString(read("lang/" + locale + "/views"));
            assertEquals(YamlLoader.parseString(read("lang/zh_cn/views")).keys(), keys.keys());
            for (String dialog : ShopViews.CONFIRMS) {
                var contents = read("views/dialogs/" + dialog);
                assertTrue(contents.contains("{trade.summary}"), dialog);
                assertTrue(contents.contains("source: 'shop:sample'"), dialog);
                assertFalse(contents.contains("{arg.summary}"), dialog);
                var cancel = dialog.equals("confirm") ? "cancel_quote" : "dismiss_order";
                assertTrue(contents.contains("cancel: ['open: " + cancel + " id={arg.id}']"), dialog);
                if (!dialog.equals("confirm")) {
                    assertTrue(messages.keys().contains("effect-" + dialog));
                    assertTrue(messages.keys().contains("success-" + dialog));
                }
            }
            var options = new YamlLoadOptions(ConfigInterpolator.of(k -> keys.string(k, null)), true);
            var views = new java.util.LinkedHashSet<String>();
            ShopViews.PANELS.forEach(id -> views.add("panels/" + id));
            assertEquals(13, views.size());
            ShopViews.CONFIRMS.forEach(id -> views.add("dialogs/" + id));
            ShopForms.FORMS.keySet().forEach(id -> views.add("dialogs/" + id));
            ShopViews.DIALOGS.forEach(id -> views.add("dialogs/" + id));
            assertEquals(38, views.size());
            for (var name : views) {
                var diagnostics = new ConfigDiagnostics();
                var root = YamlLoader.parseString(name, read("views/" + name), options, diagnostics);
                diagnostics.throwIfErrors(locale);
                var menu = ViewTemplates.parse(root);
                assertNotNull(menu);
                if (menu instanceof ContainerTemplate panel) assertNavigation(panel, name);
            }
        }
    }
    private static void assertNavigation(ContainerTemplate panel, String name) {
        var layout = panel.defaultLayout();
        int base = layout.size() - 9;
        if (name.equals("panels/hub")) {
            assertEquals(13, layout.countOf('.'));
            assertEquals(base + 7, layout.firstSlot('X'));
            return;
        }
        assertEquals(base + 1, layout.firstSlot('H'), name);
        assertEquals(base + 4, layout.firstSlot('p'), name);
        assertEquals(base + 7, Math.max(layout.firstSlot('K'), layout.firstSlot('X')), name);
        if (name.equals("panels/quantity")) {
            assertEquals(45, layout.size());
            assertEquals(22, layout.firstSlot('P'));
            assertArrayEquals(new int[]{11, 13, 15}, layout.slotsOf('='));
            assertEquals(1, layout.countOf('P'));
            assertEquals("shop:sample", panel.slotRule('P').sourceId());
            assertArrayEquals(new int[]{19, 20, 21, 23, 24, 25}, layout.slotsOf('-'));
            assertArrayEquals(new int[]{30, 32}, layout.slotsOf('.'));
            var preset = panel.slotRule('=').branches().get(1);
            assertTrue(preset.explicitActions() && preset.actions().isEmpty());
            assertTrue(preset.display().text().lore().isEmpty());
            var steps = panel.slotRule('-');
            assertFalse(steps.fallbackActions().resolve(MenuClick.Action.LEFT).isEmpty());
            assertTrue(steps.fallbackActions().resolve(MenuClick.Action.RIGHT).isEmpty());
            assertTrue(steps.branches().getFirst().display().text().lore().isEmpty());
            assertTrue(steps.branches().getFirst().explicitActions() && steps.branches().getFirst().actions().isEmpty());
            return;
        }
        for (char arrow : new char[]{'<', '>'}) {
            assertEquals(base + (arrow == '<' ? 0 : 8), layout.firstSlot(arrow));
            var rule = panel.slotRule(arrow);
            assertFalse(rule.fallbackActions().resolve(MenuClick.Action.LEFT).isEmpty());
            assertTrue(rule.fallbackActions().resolve(MenuClick.Action.HOTBAR_SWAP).isEmpty());
            var disabled = rule.branches().getFirst();
            assertTrue(disabled.explicitActions() && disabled.actions().isEmpty());
        }
        assertFalse(panel.slotRule('.').branches().get(1).actions().resolve(MenuClick.Action.LEFT).isEmpty());
    }
}
