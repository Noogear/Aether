package com.aether.sky.app.i18n;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.text.MessageBundle;
import com.aether.engine.text.SafeMiniMessage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.json.JSONComponentSerializer;
import net.kyori.adventure.translation.GlobalTranslator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SkyMessagesTest {
    @Test
    void teamChatRendersNestedKeysOncePerRecipientAndKeepsLiteralInput(@TempDir Path dir) {
        try (var scope = new ResourceScope(ex -> { throw new AssertionError(ex); })) {
            var bundle = new MessageBundle("sky", dir, path -> getClass().getResourceAsStream("/" + path), scope);
            var message = bundle.render("chat", bundle.render("team"), "<red>$1", "Alice")
                    .append(Component.text("<arg:0>"));
            assertEquals("[Team · <red>$1] Alice  <arg:0>", plain(message, Locale.US));
            assertEquals("[队伍 · <red>$1] Alice  <arg:0>", plain(message, Locale.SIMPLIFIED_CHINESE));
            assertEquals("Team", plain(bundle.render("team"), Locale.UK));
            assertEquals("队伍", plain(bundle.render("team"), Locale.GERMANY));

            var json = JSONComponentSerializer.json();
            var notice = bundle.render("updated", "Island", bundle.render("actions.menu"));
            var afterLogin = json.deserialize(json.serialize(notice));
            assertEquals("Island · " + plain(bundle.render("actions.menu"), Locale.US), plain(afterLogin, Locale.US));
            assertEquals("Island · " + bundle.text(null, "actions.menu"), plain(afterLogin, Locale.CHINA));
        }
    }

    private static String plain(Component message, Locale locale) {
        return SafeMiniMessage.plainText(GlobalTranslator.render(message, locale));
    }
}
