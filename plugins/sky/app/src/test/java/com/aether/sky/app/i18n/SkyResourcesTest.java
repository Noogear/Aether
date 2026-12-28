package com.aether.sky.app.i18n;

import com.aether.core.config.YamlLoader;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

final class SkyResourcesTest {
    private static final Pattern INPUT = Pattern.compile("<arg:\\d+>");
    private static final Pattern VIEW_ARG = Pattern.compile("\\{arg\\.[\\w.-]+}");
    private static final Pattern LABEL = Pattern.compile("\\$\\{([\\w-]+)}");
    private static final Pattern MESSAGE = Pattern.compile(
            "(?:SkyProblem|sky\\.message)\\(\"([\\w.-]+)\"(?!\\s*\\+)|(?:sky\\.text|messages\\.text|notifyPlayer|hudProgress)\\([^,\\n]+, \"([\\w.-]+)\"(?!\\s*\\+)");
    private static final Pattern STRING_LITERAL = Pattern.compile("\"([\\w.-]+)\"");
    private static final Pattern LITERAL = Pattern.compile("(?:sendMessage|sendActionBar|Component\\.text)\\(\\s*\"(?:[^\"\\s]|\\s+[\\(/])|\\p{IsHan}");
    private static final List<String> DYNAMIC_PREFIXES = List.of(
            "permissions.", "actions.", "worlds.", "presets.", "access.from-", "addons.biome-cat-"
    );
    private static final Set<String> DYNAMIC_KEYS = Set.of(
            "custom", "access.unlink-hint",
            "addons.deposit", "addons.withdraw", "addons.divide", "addons.weighted",
            "help-groups.island", "help-groups.team", "help-groups.access", "help-groups.addons",
            "addons.size", "addons.members", "addons.coops", "addons.homes", "addons.warps", "addons.minions",
            "addons.sell_chests", "addons.decor", "addons.bank_capacity_minor",
            "addons.machine_boost", "addons.island_fly"
    );

    @Test void messagesAndViewsHaveMatchingTranslationsAndNoDeadKeys() throws IOException {
        Set<String> keys = new HashSet<>(translated(Path.of("src/main/resources"), "messages", false));
        var defaults = PermissionPolicyConfig.defaults().global().seed();
        for (String id : defaults.initialTemplates().keySet()) {
            assertTrue(keys.contains("permissions.templates." + id), id);
        }
        for (String id : defaults.presets().keySet()) {
            assertTrue(keys.contains("presets." + id + ".name"), id);
            assertTrue(keys.contains("presets." + id + ".desc"), id);
        }
        Set<String> referencedLiterals = new HashSet<>();
        for (String module : List.of("app", "api", "domain", "addons/skyblock", "addons/growth", "addons/bank",
                "addons/warps", "addons/biomes", "addons/decor")) {
            Path main = Path.of("..", module, "src/main");
            if (Files.isDirectory(main.resolve("resources/views"))) checkViews(main.resolve("resources"));
            try (var paths = Files.walk(main.resolve("java"))) {
                for (var file : paths.filter(f -> f.toString().endsWith(".java")).toList()) {
                    String code = Files.readString(file);
                    assertFalse(LITERAL.matcher(code).find(), file.toString());
                    var litMatcher = STRING_LITERAL.matcher(code);
                    while (litMatcher.find()) referencedLiterals.add(litMatcher.group(1));
                    var matcher = MESSAGE.matcher(code);
                    while (matcher.find()) {
                        String key = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
                        assertTrue(keys.contains(key), file + " missing " + key);
                    }
                }
            }
        }
        List<String> deadKeys = keys.stream()
                .filter(k -> !referencedLiterals.contains(k) && !isDynamicKey(k))
                .sorted().toList();
        assertEquals(List.of(), deadKeys, "Dead keys in messages.yml");
    }

    private static boolean isDynamicKey(String key) {
        if (DYNAMIC_KEYS.contains(key)) return true;
        for (String prefix : DYNAMIC_PREFIXES) {
            if (key.startsWith(prefix)) return true;
        }
        return false;
    }

    private static Set<String> translated(Path resources, String section, boolean checkViewArgs) {
        Map<String, String> zh = YamlLoader.loadFile(resources.resolve("lang/zh_cn/" + section + ".yml")).flattenStrings();
        Map<String, String> en = YamlLoader.loadFile(resources.resolve("lang/en_us/" + section + ".yml")).flattenStrings();
        assertEquals(zh.keySet(), en.keySet(), section);
        for (var entry : zh.entrySet()) {
            assertEquals(params(entry.getValue()), params(en.get(entry.getKey())), section + "." + entry.getKey());
            if (checkViewArgs) {
                assertEquals(viewArgs(entry.getValue()), viewArgs(en.get(entry.getKey())), section + " args ." + entry.getKey());
            }
        }
        return Set.copyOf(zh.keySet());
    }

    private static List<String> params(String value) {
        assertFalse(value.isBlank());
        return INPUT.matcher(value).results().map(m -> m.group()).sorted().toList();
    }

    private static List<String> viewArgs(String value) {
        return VIEW_ARG.matcher(value).results().map(m -> m.group()).sorted().toList();
    }

    private static void checkViews(Path resources) throws IOException {
        var labels = translated(resources, "views", true);
        Set<String> used = new HashSet<>();
        try (var paths = Files.walk(resources.resolve("views"))) {
            for (Path file : paths.filter(f -> f.toString().endsWith(".yml")).toList()) {
                var matcher = LABEL.matcher(Files.readString(file));
                while (matcher.find()) {
                    String key = matcher.group(1);
                    assertTrue(labels.contains(key), file + " missing " + key);
                    used.add(key);
                }
            }
        }
        List<String> deadLabels = labels.stream().filter(k -> !used.contains(k)).sorted().toList();
        assertEquals(List.of(), deadLabels, "Dead keys in " + resources + "/lang/*/views.yml");
    }
}
