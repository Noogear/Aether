package com.aether.engine.ui.dialog;

import io.papermc.paper.dialog.DialogResponseView;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class FormDialogTest {

    enum SortOrder { PRICE_ASC, PRICE_DESC, NEWEST }

    @Test
    void formResponseProvidesSafeTypedParsingAndFallbacks() {
        DialogResponseView view = fakeView(
                Map.of("query", "  diamond sword  ", "amount", "64", "rate", "12.5", "bad", "abc", "sort", "price_desc"),
                Map.of("enabled", Boolean.TRUE),
                Map.of("slider", 7.6F, "nan", Float.NaN)
        );
        FormResponse resp = new FormResponse(view);

        assertEquals("  diamond sword  ", resp.text("query", "x"));
        assertEquals("fallback", resp.text("missing", "fallback"));
        assertEquals("diamond sword", resp.trimmedText("query"));
        assertEquals("", resp.trimmedText("missing"));
        assertTrue(resp.bool("enabled", false));
        assertFalse(resp.bool("missing_bool", false));
        assertEquals(7.6F, resp.number("slider", 1.0F), 1e-6F);
        assertEquals(8, resp.integer("slider", 0));
        assertEquals(1.0F, resp.number("nan", 1.0F), 1e-6F);
        assertEquals(3, resp.integer("missing_slider", 3));
        assertEquals("price_desc", resp.option("sort"));
        assertNull(resp.option("missing_opt"));
        assertEquals(SortOrder.PRICE_DESC, resp.enumOption("sort", SortOrder.class, SortOrder.NEWEST));
        assertEquals(SortOrder.NEWEST, resp.enumOption("bad", SortOrder.class, SortOrder.NEWEST));
        assertEquals(OptionalLong.of(64L), resp.parseLong("amount"));
        assertEquals(OptionalLong.empty(), resp.parseLong("bad"));
        assertEquals(OptionalDouble.of(12.5D), resp.parseDouble("rate"));
        assertEquals(OptionalDouble.empty(), resp.parseDouble("bad"));
    }

    @Test
    void formDialogValidatesInputInvariantsHeadless() {
        FormDialog builder = FormDialog.builder(Component.text("Settings"));
        assertThrows(IllegalArgumentException.class, () -> builder.slider("s", Component.text("S"), 10.0F, 5.0F, 1.0F, 5.0F));
        assertThrows(IllegalArgumentException.class, () -> builder.choice("c", Component.text("C"), List.of()));
        assertThrows(IllegalArgumentException.class, () -> builder.columns(0));
        assertThrows(IllegalArgumentException.class, () -> builder.columns(5));
        assertThrows(IllegalArgumentException.class, () -> builder.callbackLifetime(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> FormDialog.Option.of("  ", Component.text("Blank")));
    }

    private static DialogResponseView fakeView(
            Map<String, String> texts, Map<String, Boolean> bools, Map<String, Float> floats
    ) {
        return (DialogResponseView) Proxy.newProxyInstance(
                DialogResponseView.class.getClassLoader(),
                new Class<?>[]{DialogResponseView.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getText" -> texts.get(args[0]);
                    case "getBoolean" -> bools.get(args[0]);
                    case "getFloat" -> floats.get(args[0]);
                    default -> throw new UnsupportedOperationException("Unexpected call: " + method.getName());
                }
        );
    }
}
