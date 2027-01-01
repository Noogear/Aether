package com.aether.shop.addon.playershop;

import com.aether.core.config.*;
import com.aether.engine.ui.view.ViewTemplates;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class BoxViewsTest {
    private String read(String name) throws IOException {
        try (var stream = getClass().getResourceAsStream("/" + name + ".yml")) {
            assertNotNull(stream);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test void disabledDirectionsAndOneSidedPricesShareTheSameRules() {
        assertTrue(Box.Terms.valid(0, 50));
        assertTrue(Box.Terms.valid(50, 0));
        assertTrue(Box.Terms.valid(50, 50));
        assertFalse(Box.Terms.valid(0, 0));
        assertFalse(Box.Terms.valid(50, 51));
        assertFalse(Box.Terms.valid(-1, 1));
    }

    @Test void eachDirectionRespectsItsOwnPriceSpaceAndStackLimit() {
        assertEquals(0, BoxPanel.limit(0, 16, 64));
        assertEquals(0, BoxPanel.limit(40, 0, 64));
        assertEquals(5, BoxPanel.limit(40, 5, 64));
        assertEquals(16, BoxPanel.limit(40, 200, 16));
        assertEquals(1, BoxPanel.limit(Long.MAX_VALUE, 200, 64));
        var terms = new Box.Terms("sample", com.aether.gameplay.economy.CurrencyId.COINS, 30, 5, false);
        assertEquals("sold-out", BoxPanel.unavailable(terms, true, 0));
        assertEquals("full", BoxPanel.unavailable(terms, false, 0));
        assertEquals("none-held", BoxPanel.unavailable(terms, false, 7));
    }

    @Test void localizedYamlAndViewTemplatesCompileForBothLanguages() throws IOException {
        var zh = YamlLoader.parseString(read("lang/zh_cn/messages")).keys();
        for (var locale : List.of("zh_cn", "en_us")) {
            var messages = YamlLoader.parseString(read("lang/" + locale + "/messages"));
            assertEquals(zh, messages.keys());
            var keys = YamlLoader.parseString(read("lang/" + locale + "/views"));
            assertEquals(YamlLoader.parseString(read("lang/zh_cn/views")).keys(), keys.keys());
            for (String operation : List.of("create", "price", "pause", "resume", "stock", "remove", "reconcile", "sell")) {
                assertTrue(messages.keys().contains("done-" + operation), operation);
            }
            var options = new YamlLoadOptions(ConfigInterpolator.of(k -> keys.string(k, null)), true);
            var views = List.of("panels/store", "dialogs/amount", "dialogs/prices", "dialogs/confirm", "dialogs/remove", "dialogs/result", "dialogs/manager", "dialogs/history");
            for (var name : views) {
                var diagnostics = new ConfigDiagnostics();
                var root = YamlLoader.parseString(name, read("views/" + name), options, diagnostics);
                diagnostics.throwIfErrors(locale);
                var view = ViewTemplates.parse(root);
                assertNotNull(view);
                if (name.equals("dialogs/amount") || name.equals("dialogs/prices")) {
                    assertTrue(read("views/" + name).contains("{form.problem}"));
                    assertTrue(((com.aether.engine.ui.view.dialog.DialogTemplate) view).options().seamless());
                }
                if (name.equals("dialogs/confirm")) {
                    assertTrue(read("views/" + name).contains("cancel: ['open: cancel_quote id={arg.id}']"));
                }
                if (view instanceof com.aether.engine.ui.view.container.ContainerTemplate panel) {
                    for (var role : List.of("customer", "owner")) {
                        assertEquals(45, panel.layout(role).size());
                        assertEquals(22, panel.layout(role).firstSlot('P'));
                        assertEquals(1, panel.layout(role).countOf('P'));
                    }
                    assertEquals("shop:sample", panel.slotRule('P').sourceId());
                    assertEquals(7, panel.layout("owner").countOf('.'));
                    assertEquals(0, panel.layout("owner").countOf('-'));
                    assertArrayEquals(new int[]{11, 13, 15, 30, 32}, panel.layout("customer").slotsOf('.'));
                    assertArrayEquals(new int[]{19, 20, 21, 23, 24, 25}, panel.layout("customer").slotsOf('-'));
                    assertTrue(panel.slotRule('-').branches().getFirst().display().text().lore().isEmpty());
                    assertEquals(43, panel.defaultLayout().firstSlot('X'));
                    assertEquals(40, panel.defaultLayout().firstSlot('Z'));
                } else assertTrue(view.sourceIds().contains(name.endsWith("history") ? "playershop:history" : "shop:sample"), name);
            }
        }
    }
}
