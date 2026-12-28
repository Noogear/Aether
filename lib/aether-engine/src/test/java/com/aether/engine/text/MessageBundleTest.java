package com.aether.engine.text;

import java.util.Map;
import java.lang.reflect.Proxy;
import org.bukkit.entity.Player;
import com.aether.core.kernel.ResourceScope;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.translation.GlobalTranslator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class MessageBundleTest {
    @Test
    void nativeArgumentsListsAndScopeBoundAtomicReload(@TempDir Path dir) throws Exception {
        var global = GlobalTranslator.translator();
        var key = Component.translatable("aether.sample.ready");
        try (var scope = new ResourceScope(ex -> { throw new AssertionError(ex); })) {
            var bundle = new MessageBundle("sample", dir, path -> {
                String label = path.contains("en_us") ? "Ready" : "就绪";
                String yaml = "prefix: '[A] '\nready: '<prefix>" + label
                        + "'\nhello: '<target> <amount>'\nlines:\n  - '<prefix>One'\n  - '<arg:0>'\n";
                return new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
            }, scope);
            var british = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                    (p, method, args) -> Locale.UK);
            assertEquals("Custom", bundle.label(british, Map.of("en_us", "Custom"), "ready", null));
            assertEquals("Local", bundle.label(british, Map.of("en_gb", "Local", "en_us", "Other"), "ready", null));
            assertEquals("[A] Ready", bundle.label(british, Map.of("zh_cn", "默认"), "ready", null));
            assertEquals("默认", bundle.label(british, Map.of("zh_cn", "默认"), "unknown", null));
            assertNull(bundle.label(british, Map.of(), "unknown", null));
            assertEquals("unknown", bundle.label(british, Map.of("de_de", "Fremd"), "unknown", "unknown"));
            assertTrue(MessageBundle.hasTranslation(Component.text("nested").append(key)));
            assertFalse(MessageBundle.hasTranslation(Component.text("plain")));
            assertSame(bundle.render("ready"), bundle.render("ready"));
            assertSame(bundle.render("ready"), bundle.render("ready", new Object[0]));
            assertEquals("unknown", plain(bundle.render("unknown", "unused")));
            assertTrue(global.sources().iterator().hasNext());
            assertEquals("[A] Ready", plain(bundle.render("ready")));
            assertEquals("[A] 就绪", bundle.text(null, "ready"));
            assertEquals("missing", plain(bundle.render("missing")));
            assertEquals("[A] One\n<red>", plain(bundle.render("lines", "<red>")));
            assertEquals("<red>$1 5", plain(bundle.render("hello", TextTags.of("target", "<red>$1", "amount", 5))));

            Path english = dir.resolve("lang/en_us/messages.yml");
            Files.writeString(english, "ready: 'New'\n");
            var prepared = bundle.prepareReload();
            assertEquals("[A] Ready", plain(key));
            prepared.commit();
            assertEquals("New", plain(key));
            assertEquals("[A] 就绪", bundle.text(null, "ready"));
            prepared.rollback();
            assertEquals("[A] Ready", plain(key));
            Files.writeString(english, "ready: [unterminated\n");
            assertThrows(RuntimeException.class, bundle::prepareReload);
            assertEquals("[A] Ready", plain(key));
        }
        assertEquals(key, GlobalTranslator.render(key, Locale.US));
    }

    private static String plain(Component key) {
        return SafeMiniMessage.plainText(GlobalTranslator.render(key, Locale.US));
    }
}
