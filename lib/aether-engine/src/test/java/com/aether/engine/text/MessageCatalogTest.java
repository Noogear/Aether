package com.aether.engine.text;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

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
                """;
        MessageCatalog catalog = MessageCatalog.of(
                "test-lang",
                langFile,
                () -> new ByteArrayInputStream(defaultLang.getBytes(StandardCharsets.UTF_8))
        );

        // O(1) cached identity for static messages
        Component first = catalog.render("ready");
        Component second = catalog.render("ready");
        assertSame(first, second);
        assertEquals("[Aether] System online", PlainTextComponentSerializer.plainText().serialize(first));

        // Untrusted player input cannot inject MiniMessage tags
        Component injected = catalog.render("paid", TextTags.of("amount", "100", "target", "<red>Hacker</red>"));
        assertEquals("[Aether] Sent 100 to <red>Hacker</red>", PlainTextComponentSerializer.plainText().serialize(injected));

        // Two-phase reload
        Files.writeString(langFile, "prefix: \"[V3] \"\nready: \"<prefix>Updated\"\n", StandardCharsets.UTF_8);
        catalog.prepareReload().commit();
        assertEquals("[V3] Updated", PlainTextComponentSerializer.plainText().serialize(catalog.render("ready")));
    }
}
