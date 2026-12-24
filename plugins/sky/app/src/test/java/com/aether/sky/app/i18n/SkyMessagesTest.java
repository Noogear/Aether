package com.aether.sky.app.i18n;

import com.aether.engine.text.MessageCatalog;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SkyMessagesTest {
    @Test void unparsedPlaceholderSubstitutionIsLiteralAndSinglePass(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("messages.yml");
        Files.writeString(file, "sample: \"x <arg0> <arg1>\"\n");
        MessageCatalog catalog = MessageCatalog.builder("sky-test", file).build();
        String rendered = PlainTextComponentSerializer.plainText().serialize(
                catalog.render("sample",
                        Placeholder.unparsed("arg0", "$1<arg1>"),
                        Placeholder.unparsed("arg1", "y")));
        assertEquals("x $1<arg1> y", rendered);
    }
}
