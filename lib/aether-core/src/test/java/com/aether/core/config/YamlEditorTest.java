package com.aether.core.config;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class YamlEditorTest {
    @Test void updatesAndInsertsFlowMapWithBraceInTrailingComment() {
        String source = """
                # Catalog header
                stone:
                  item: STONE
                  buy: {coins: 50} # keep {brace} note
                  sell: {coins: 10}
                """;
        String updated = YamlEditor.parse(source)
                .set(80L, "stone", "buy", "coins")
                .set(5L, "stone", "buy", "gems")
                .render();

        assertTrue(updated.contains("# Catalog header"));
        assertTrue(updated.contains("# keep {brace} note"));
        var parsed = YamlLoader.parseString(updated);
        assertEquals(80L, parsed.section("stone").section("buy").longValue("coins", -1));
        assertEquals(5L, parsed.section("stone").section("buy").longValue("gems", -1));
    }

    @Test void updatesMultiLineFlowMapCleanly() {
        String source = """
                stone:
                  buy: {
                    coins: 50
                  }
                """;
        String updated = YamlEditor.parse(source)
                .set(20L, "stone", "buy", "gems")
                .render();
        var parsed = YamlLoader.parseString(updated);
        assertEquals(50L, parsed.section("stone").section("buy").longValue("coins", -1));
        assertEquals(20L, parsed.section("stone").section("buy").longValue("gems", -1));
    }

    @Test void removesTopLevelEntryWithoutDroppingNextEntryHeaderComment() {
        String source = """
                # stone comment
                stone:
                  item: STONE

                # dirt comment
                dirt:
                  item: DIRT
                """;
        var editor = YamlEditor.parse(source);
        assertTrue(editor.remove("stone"));
        assertFalse(editor.remove("missing"));
        String updated = editor.render();

        assertFalse(updated.contains("STONE"));
        assertTrue(updated.contains("# dirt comment"));
        var parsed = YamlLoader.parseString(updated);
        assertNull(parsed.asNode().child("stone"));
        assertEquals("DIRT", parsed.section("dirt").string("item", ""));
    }

    @Test void addsNestedMappingWithSafeEscapingAndInsertsMissingScalar() {
        String source = """
                stone:
                  item: STONE
                """;
        var entry = new LinkedHashMap<String, Object>();
        entry.put("item", "custom:gem:rare");
        entry.put("tax-ppm", 0);
        String updated = YamlEditor.parse(source)
                .set(25_000, "stone", "tax-ppm")
                .putMapping(entry, false, "rare_gem")
                .putMapping(Map.of("coins", 120L), true, "rare_gem", "buy")
                .render();

        var parsed = YamlLoader.parseString(updated);
        assertEquals(25_000, parsed.section("stone").intValue("tax-ppm", -1));
        assertEquals("custom:gem:rare", parsed.section("rare_gem").string("item", ""));
        assertEquals(120L, parsed.section("rare_gem").section("buy").longValue("coins", -1));
    }
}
