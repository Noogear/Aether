package com.aether.sky.addon.oneblock;

import com.aether.core.config.ContentPacks;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.sky.addon.oneblock.pack.OneBlockCatalog;
import com.aether.sky.addon.oneblock.rules.OneBlockPack;
import com.aether.sky.addon.oneblock.stage.OneBlockConfig;
import com.aether.sky.addon.oneblock.stage.OneBlockPhasePack;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

public final class OneBlockExamples {
    private OneBlockExamples() {}
    public static final OneBlockConfig.PhaseCatalog PHASES = phases();
    public static final OneBlockPack FULL = rules("full_challenge");
    public static final OneBlockPack LOOP = rules("skyblock_loop");
    public static final OneBlockPack VANILLA = rules("vanilla");

    public static OneBlockPack forPreset(String preset) {
        return switch (preset) {
            case "full_challenge" -> FULL;
            case "skyblock_loop" -> LOOP;
            case "vanilla" -> VANILLA;
            default -> rules(preset);
        };
    }

    public static String text(String path) {
        try (var stream = Objects.requireNonNull(OneBlockExamples.class.getResourceAsStream("/" + path), path)) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    public static Map<String, YamlSection> files() {
        Map<String, YamlSection> rules = new HashMap<>();
        for (String key : ContentPacks.index("packs/default/content.index", n -> OneBlockExamples.class.getResourceAsStream("/" + n))) {
            rules.put(key, YamlLoader.parseString(text("packs/default/" + key)));
        }
        return rules;
    }

    private static OneBlockPack rules(String mode) { return rules(mode, files()); }

    public static OneBlockPack rules(String mode, Map<String, YamlSection> files) {
        var catalog = new OneBlockCatalog();
        catalog.add("default", "pack", YamlLoader.parseString(text("packs/default/pack.yml")));
        files.forEach((name, row) -> {
            if (name.startsWith("lang/")) catalog.language("default", name.substring(5), row);
            else catalog.add("default", name.substring(0, name.indexOf('/')), row);
        });
        String id = "default:" + mode;
        return new OneBlockPack(id, PHASES, catalog.assemble(id));
    }

    public static String gamePath(String id) {
        String suffix = "/" + id + ".yml";
        for (String key : ContentPacks.index("packs/default/content.index", n -> OneBlockExamples.class.getResourceAsStream("/" + n))) {
            if (key.startsWith("games/") && key.endsWith(suffix)) return key;
        }
        throw new IllegalArgumentException("Unknown bundled game: " + id);
    }

    public static void extend(Map<String, YamlSection> files, YamlSection fragment) {
        String path = gamePath("progression");
        var game = files.get(path);
        var fields = new java.util.LinkedHashMap<>(game.section("instances").rawMap());
        fields.putAll(fragment.section("instances").rawMap());
        var next = game.withValue("instances", fields);
        if (fragment.contains("math.tables")) {
            var math = new java.util.LinkedHashMap<>(next.section("math").rawMap());
            math.put("tables", fragment.section("math.tables").rawMap());
            next = next.withValue("math", math);
        }
        files.put(path, next);
    }

    private static OneBlockConfig.PhaseCatalog phases() {
        Map<String, YamlSection> files = new HashMap<>();
        for (String path : ContentPacks.index("packs/default/phases.index", n -> OneBlockExamples.class.getResourceAsStream("/" + n))) {
            files.put(path, OneBlockCatalog.phase("default", path, YamlLoader.parseString(text("packs/default/phases/" + path))));
        }
        return OneBlockPhasePack.compileValidated(files);
    }
}
