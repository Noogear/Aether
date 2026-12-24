package com.aether.sky.app.i18n;

import com.aether.core.config.YamlLoader;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

final class SkyResourcesTest {
    private static final Pattern INPUT = Pattern.compile("\\{\\d}");
    private static final Pattern LABEL = Pattern.compile("\\$\\{([\\w-]+)}");
    private static final Pattern MESSAGE = Pattern.compile("SkyProblem\\(\"([\\w.-]+)\"|(?:sky\\.text|notifyPlayer)\\([^,\\n]+, \"([\\w.-]+)\"(?!\\s*\\+)");
    private static final Pattern LITERAL = Pattern.compile("(?:sendMessage|sendActionBar|Component\\.text)\\(\\s*\"[^\"\\s]|\\p{IsHan}");

    @Test void messagesAndViewsHaveMatchingTranslations() throws IOException {
        Set<String> keys = new HashSet<>();
        Path resources = Path.of("src/main/resources");
        for (String section : List.of("messages", "errors", "menus", "access", "actions", "permissions", "addons")) {
            for (String key : translated(resources, section)) keys.add(section.equals("messages") ? key : section + "." + key);
        }
        for (String module : List.of("app", "api", "domain", "addons/skyblock", "addons/scanner", "addons/bank",
                "addons/warps", "addons/biomes", "addons/decor", "addons/maps", "addons/quests")) {
            Path main = Path.of("..", module, "src/main");
            if (Files.isDirectory(main.resolve("resources/views"))) checkViews(main.resolve("resources"));
            try (var paths = Files.walk(main.resolve("java"))) {
                for (var file : paths.filter(f -> f.toString().endsWith(".java")).toList()) {
                    String code = Files.readString(file);
                    assertFalse(LITERAL.matcher(code).find(), file.toString());
                    var matcher = MESSAGE.matcher(code);
                    while (matcher.find()) {
                        String key = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
                        assertTrue(keys.contains(key), file + " missing " + key);
                    }
                }
            }
        }
    }

    private static Set<String> translated(Path resources, String section) {
        var zh = YamlLoader.loadFile(resources.resolve("lang/zh_cn/" + section + ".yml"));
        var en = YamlLoader.loadFile(resources.resolve("lang/en_us/" + section + ".yml"));
        assertEquals(Set.copyOf(zh.keys()), Set.copyOf(en.keys()), section);
        for (String key : zh.keys()) {
            assertEquals(params(zh.string(key, "")), params(en.string(key, "")), section + "." + key);
        }
        return Set.copyOf(zh.keys());
    }

    private static List<String> params(String value) {
        assertFalse(value.isBlank());
        return INPUT.matcher(value).results().map(m -> m.group()).sorted().toList();
    }

    private static void checkViews(Path resources) throws IOException {
        var labels = translated(resources, "views");
        try (var paths = Files.walk(resources.resolve("views"))) {
            for (Path file : paths.filter(f -> f.toString().endsWith(".yml")).toList()) {
                var matcher = LABEL.matcher(Files.readString(file));
                while (matcher.find()) assertTrue(labels.contains(matcher.group(1)), file + " missing " + matcher.group(1));
            }
        }
    }
}
