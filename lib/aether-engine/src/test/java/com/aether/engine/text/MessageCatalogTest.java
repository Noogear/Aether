package com.aether.engine.text;

import com.aether.core.kernel.ResourceScope;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.translation.GlobalTranslator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

final class MessageCatalogTest {

    @Test
    void rendersPreCachedStaticEntriesPreventsTagInjectionAndReloadsAtomically(@TempDir Path tempDir) throws Exception {
        Path langFile = tempDir.resolve("zh_CN.yml");
        String defaultLang = """
                prefix: "<gold>[Aether]</gold> "
                ready: "<prefix><green>System online</green>"
                paid: "<prefix>Sent <amount> to <target>"
                help:
                  - "<prefix>Line 1 {ctx.tag}"
                  - "User: <user>"
                """;
        MessageCatalog catalog = MessageCatalog.builder("test-lang", langFile)
                .defaultResource(() -> new ByteArrayInputStream(defaultLang.getBytes(StandardCharsets.UTF_8)))
                .build();

        // O(1) cached identity for static messages
        Component first = catalog.render("ready");
        Component second = catalog.render("ready");
        assertSame(first, second);
        assertEquals("[Aether] System online", PlainTextComponentSerializer.plainText().serialize(first));

        // Untrusted player input cannot inject MiniMessage tags
        Component injected = catalog.render("paid", TextTags.of("amount", "100", "target", "<red>Hacker</red>"));
        assertEquals("[Aether] Sent 100 to <red>Hacker</red>", PlainTextComponentSerializer.plainText().serialize(injected));

        // Pre-compiled list caching, dynamic TagResolver / TextParams list rendering, and single-component list fallback
        var staticList1 = catalog.renderList("help");
        var staticList2 = catalog.renderList("help");
        assertSame(staticList1, staticList2);
        assertSame(catalog.render("help"), catalog.render("help"));
        assertEquals("[Aether] Line 1 {ctx.tag}\nUser: <user>",
                PlainTextComponentSerializer.plainText().serialize(catalog.render("help")));
        assertEquals(2, staticList1.size());
        assertEquals("[Aether] Line 1 {ctx.tag}", PlainTextComponentSerializer.plainText().serialize(staticList1.get(0)));
        var dynamicList = catalog.renderList("help", TextTags.of("user", "Alice"));
        assertEquals("User: Alice", PlainTextComponentSerializer.plainText().serialize(dynamicList.get(1)));
        var paramList = catalog.renderList("help", null, null, null, TextParams.ofMap(Map.of("ctx.tag", "V3")), TextTags.of("user", "Bob"));
        assertEquals("[Aether] Line 1 V3", PlainTextComponentSerializer.plainText().serialize(paramList.get(0)));
        assertEquals("User: Bob", PlainTextComponentSerializer.plainText().serialize(paramList.get(1)));
        assertEquals("[Aether] Line 1 {ctx.tag}\nUser: Alice",
                PlainTextComponentSerializer.plainText().serialize(catalog.render("help", TextTags.of("user", "Alice"))));

        // Two-phase reload + native Adventure 5.2 TranslationStore / GlobalTranslator integration
        try (ResourceScope scope = new ResourceScope(ex -> {
            throw new AssertionError(ex);
        })) {
            catalog.registerGlobalTranslations(Key.key("aether", "test_lang"), "aether.test", Locale.SIMPLIFIED_CHINESE, scope);
            Component translatedBefore = GlobalTranslator.render(Component.translatable("aether.test.ready"), Locale.SIMPLIFIED_CHINESE);
            assertEquals("[Aether] System online", PlainTextComponentSerializer.plainText().serialize(translatedBefore));
            Component translatedHelp = GlobalTranslator.render(Component.translatable("aether.test.help"), Locale.SIMPLIFIED_CHINESE);
            assertEquals("[Aether] Line 1 {ctx.tag}\nUser: <user>", PlainTextComponentSerializer.plainText().serialize(translatedHelp));

            Files.writeString(langFile, "prefix: \"[V3] \"\nready: \"<prefix>Updated\"\n", StandardCharsets.UTF_8);
            catalog.prepareReload().commit();
            assertEquals("[V3] Updated", PlainTextComponentSerializer.plainText().serialize(catalog.render("ready")));
            Component translatedAfter = GlobalTranslator.render(Component.translatable("aether.test.ready"), Locale.SIMPLIFIED_CHINESE);
            assertEquals("[V3] Updated", PlainTextComponentSerializer.plainText().serialize(translatedAfter));
        }
    }
}
