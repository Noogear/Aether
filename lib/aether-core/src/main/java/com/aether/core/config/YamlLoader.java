package com.aether.core.config;

import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Safe YAML loader built directly on Paper 26.3's bundled {@code org.yaml:snakeyaml:2.2}
 * ({@link SafeConstructor} + hardened {@link LoaderOptions}: zero arbitrary-type construction, zero extra downloads).
 */
public final class YamlLoader {

    private YamlLoader() {}

    public static YamlSection parseString(String yamlText) {
        Objects.requireNonNull(yamlText, "yamlText");
        if (yamlText.isBlank()) {
            return YamlSection.EMPTY;
        }
        Object loaded = newSafeYaml().load(yamlText);
        return toSection(loaded);
    }

    public static YamlSection loadStream(InputStream input) {
        Objects.requireNonNull(input, "input");
        try {
            return parseString(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading YAML stream", ex);
        }
    }

    public static YamlSection loadFile(Path path) {
        Objects.requireNonNull(path, "path");
        if (!Files.exists(path)) {
            return YamlSection.EMPTY;
        }
        try {
            return parseString(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading YAML file: " + path, ex);
        }
    }

    /** Copies the default resource to {@code target} if missing, then loads and parses {@code target}. */
    public static YamlSection loadOrCreate(Path target, @Nullable Supplier<@Nullable InputStream> defaultSupplier) {
        ensureDefaultFile(target, defaultSupplier);
        return loadFile(target);
    }

    public static void ensureDefaultFile(Path target, @Nullable Supplier<@Nullable InputStream> defaultSupplier) {
        Objects.requireNonNull(target, "target");
        if (Files.exists(target) || defaultSupplier == null) {
            return;
        }
        try (InputStream stream = defaultSupplier.get()) {
            if (stream == null) {
                return;
            }
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.copy(stream, target);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed writing default YAML file: " + target, ex);
        }
    }

    private static Yaml newSafeYaml() {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setAllowRecursiveKeys(false);
        options.setMaxAliasesForCollections(50);
        options.setNestingDepthLimit(50);
        return new Yaml(new SafeConstructor(options));
    }

    private static YamlSection toSection(@Nullable Object loaded) {
        if (loaded == null) {
            return YamlSection.EMPTY;
        }
        if (!(loaded instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Expected YAML mapping at document root, got: " + loaded.getClass().getSimpleName());
        }
        return new YamlSection(YamlSection.normalizeMap(map));
    }
}
