package com.aether.sky.addon.oneblock;

import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

final class OneBlockExamples {
    private OneBlockExamples() {}
    static final OneBlockConfig.PhaseCatalog PHASES = phases();
    static final OneBlockPack FULL = rules("full_challenge");
    static final OneBlockPack LOOP = rules("skyblock_loop");
    static final OneBlockPack VANILLA = rules("vanilla");

    static OneBlockPack forPreset(String preset) {
        return switch (preset) {
            case "full_challenge" -> FULL;
            case "skyblock_loop" -> LOOP;
            case "vanilla" -> VANILLA;
            default -> rules(preset);
        };
    }

    static String text(String path) {
        try (var stream = Objects.requireNonNull(OneBlockExamples.class.getResourceAsStream("/" + path), path)) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    static Map<String, YamlSection> files() {
        Map<String, YamlSection> rules = new HashMap<>();
        for (String key : OneBlockPackLoader.defaults("content", n -> OneBlockExamples.class.getResourceAsStream("/" + n))) {
            rules.put(key, YamlLoader.parseString(text("packs/default/" + key)));
        }
        return rules;
    }

    private static OneBlockPack rules(String mode) { return rules(mode, files()); }

    static OneBlockPack rules(String mode, Map<String, YamlSection> files) {
        var catalog = new OneBlockCatalog();
        catalog.add("default", "pack", YamlLoader.parseString(text("packs/default/pack.yml")));
        files.forEach((name, row) -> {
            if (name.startsWith("lang/")) catalog.language("default", name.substring(5), row);
            else catalog.add("default", name.substring(0, name.indexOf('/')), row);
        });
        String id = "default:" + mode;
        return new OneBlockPack(id, PHASES, catalog.assemble(id));
    }

    static void extend(Map<String, YamlSection> files, YamlSection fragment) {
        var game = files.get("games/progression.yml");
        var fields = new java.util.LinkedHashMap<>(game.section("instances").rawMap());
        fields.putAll(fragment.section("instances").rawMap());
        var next = game.withValue("instances", fields);
        if (fragment.contains("math.tables")) {
            var math = new java.util.LinkedHashMap<>(next.section("math").rawMap());
            math.put("tables", fragment.section("math.tables").rawMap());
            next = next.withValue("math", math);
        }
        files.put("games/progression.yml", next);
    }

    private static OneBlockConfig.PhaseCatalog phases() {
        Map<String, YamlSection> files = new HashMap<>();
        for (String path : OneBlockPackLoader.defaults("phases", n -> OneBlockExamples.class.getResourceAsStream("/" + n))) {
            files.put(path, OneBlockCatalog.phase("default", path, YamlLoader.parseString(text("packs/default/phases/" + path))));
        }
        return OneBlockPhasePack.compileValidated(files);
    }
}
