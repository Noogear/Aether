package com.aether.core.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

final class ContentPacksTest {
    private static void seed(Path packs, String index) {
        Function<String, InputStream> resources = name -> {
            String value = switch (name) {
                case "packs/demo/pack.yml" -> "priority: 3";
                case "packs/demo/content.index" -> index;
                case "packs/demo/rules/x.yml" -> "k: 1";
                default -> null;
            };
            return value == null ? null : new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
        };
        ContentPacks.seed(packs, "demo", resources, Map.of("content.index", "rules"), List.of("optional.yml"));
    }

    @Test
    void seedPublishesOnlyCompleteDirectoriesAndHonorsDeletedFiles(@TempDir Path dir) throws Exception {
        Path packs = dir.resolve("packs");
        assertThrows(IllegalStateException.class, () -> seed(packs, "missing.yml"));
        assertThrows(IllegalArgumentException.class, () -> seed(packs, "../../outside.yml"));
        assertFalse(Files.exists(packs));
        seed(packs, "x.yml");
        Path file = packs.resolve("demo/rules/x.yml");
        Files.delete(file);
        seed(packs, "x.yml");
        assertFalse(Files.exists(file));
        for (var name : List.of("a", "b", ".off")) {
            Path target = Files.createDirectories(packs.resolve(name));
            Files.writeString(target.resolve("pack.yml"), "priority: 2");
        }
        assertEquals(List.of("a", "b", "demo"), ContentPacks.discover(packs, Set.of()).stream()
                .map(ContentPacks.Manifest::namespace).toList());
        Files.writeString(packs.resolve("b/pack.yml"), "namespace: a");
        assertThrows(IllegalArgumentException.class, () -> ContentPacks.discover(packs, Set.of()));
    }

    @Test
    void closureIncludesTransitiveDependenciesWithoutGrantingDirectAccess() {
        var packs = new ContentPacks();
        packs.add("z", YamlLoader.parseString("requires: [b]"));
        packs.add("b", YamlLoader.parseString("requires: [a]"));
        assertThrows(IllegalArgumentException.class, () -> packs.closure("z"));
        packs.add("a", YamlSection.EMPTY);
        assertEquals(List.of("a", "b", "z"), List.copyOf(packs.closure("z")));
        assertFalse(packs.requires("z", "a"));
        packs.add("c", YamlLoader.parseString("requires: [c]"));
        assertThrows(IllegalArgumentException.class, () -> packs.closure("c"));
        String prev = "a";
        for (int i = 1; i <= 31; i++) {
            String id = "p" + i;
            packs.add(id, YamlLoader.parseString("requires: [" + prev + "]"));
            assertEquals(i + 1, packs.closure(id).size());
            prev = id;
        }
        packs.add("overflow", YamlLoader.parseString("requires: [p31]"));
        assertThrows(IllegalArgumentException.class, () -> packs.closure("overflow"));
    }

    @Test
    void snapshotsAreBoundedAndRejectTruncationAndTrailingBytes() {
        var root = YamlLoader.parseString("label: 世界");
        int limit = YamlSync.snapshot(root).getBytes(StandardCharsets.UTF_8).length;
        byte[] bytes = YamlSync.compressedSnapshot(root, limit);
        assertEquals(root.rawMap(), YamlSync.restoreSnapshot(bytes, 0, limit).rawMap());
        assertThrows(IllegalArgumentException.class, () -> YamlSync.compressedSnapshot(root, limit - 1));
        assertThrows(IllegalStateException.class, () -> YamlSync.restoreSnapshot(bytes, 0, limit - 1));
        assertThrows(IllegalStateException.class, () -> YamlSync.restoreSnapshot(Arrays.copyOf(bytes, bytes.length + 1), 0, limit));
        assertThrows(UncheckedIOException.class, () -> YamlSync.restoreSnapshot(Arrays.copyOf(bytes, bytes.length - 1), 0, limit));
    }
}
