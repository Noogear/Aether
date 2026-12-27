package com.aether.engine.text;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

/**
 * Offline Minecraft 26.3 vanilla {@link Material} to {@link SpriteRef} and pre-built
 * {@link Component} lookup table backed by the JAR-bundled {@code vanilla_sprites_26_3.tsv}
 * resource with constant-time {@link EnumMap} reads and deterministic fallback derivation.
 */
@ThreadSafe
public final class VanillaSpriteTable {

    private static final Logger LOGGER = LoggerFactory.getLogger(VanillaSpriteTable.class);
    private static final String RESOURCE_PATH = "com/aether/engine/item/vanilla_sprites_26_3.tsv";
    private static final Map<Material, SpriteRef> TABLE = loadBundledTable();
    private static final Map<Material, Component> COMPONENTS = prebuildComponents(TABLE);

    private VanillaSpriteTable() {}

    /** Resolves a vanilla {@link Material} to its MC 26.3 {@link SpriteRef}, or {@code null} for air. */
    public static @Nullable SpriteRef resolve(Material material) {
        if (isAirMaterial(material)) return null;
        SpriteRef exact = TABLE.get(material);
        if (exact != null) return exact;
        return deriveFallback(material);
    }

    /** Resolves a vanilla {@link Material} to a cached immutable sprite {@link Component}, or {@code null}. */
    public static @Nullable Component resolveComponent(Material material) {
        if (isAirMaterial(material)) return null;
        Component cached = COMPONENTS.get(material);
        if (cached != null) return cached;
        SpriteRef fallback = deriveFallback(material);
        return fallback != null ? fallback.toComponent() : null;
    }

    /** Resolves a vanilla material token (with or without {@code minecraft:} prefix) to a {@link SpriteRef}. */
    public static @Nullable SpriteRef resolveId(String rawId) {
        Material mat = matchVanillaMaterial(rawId);
        return mat != null ? resolve(mat) : null;
    }

    /** Resolves a vanilla material token to a cached immutable sprite {@link Component}, or {@code null}. */
    public static @Nullable Component resolveComponentById(String rawId) {
        Material mat = matchVanillaMaterial(rawId);
        return mat != null ? resolveComponent(mat) : null;
    }

    /** Matches a raw material token (optional {@code minecraft:} prefix, {@code -} or space tolerated). */
    public static @Nullable Material matchMaterial(String raw) {
        String id = raw.strip();
        if (id.isEmpty()) return null;
        if (id.regionMatches(true, 0, "minecraft:", 0, 10)) id = id.substring(10);
        if (id.indexOf(':') >= 0) return null;
        Material direct = Material.getMaterial(normalizeEnumName(id));
        return direct != null ? direct : Material.matchMaterial(id);
    }

    /** Number of explicitly mapped MC 26.3 vanilla entries loaded from the bundled TSV resource. */
    public static int bundledEntryCount() {
        return TABLE.size();
    }

    /** Loads an optional local override TSV file ({@code MATERIAL<TAB>atlas<TAB>sprite}). */
    public static Map<Material, SpriteRef> loadOverrides(Path file) {
        if (!Files.isRegularFile(file)) return Map.of();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return parseReader(reader);
        } catch (IOException ex) {
            LOGGER.warn("Failed to read vanilla sprite override table at {}", file, ex);
            return Map.of();
        }
    }

    /** Parses TSV lines ({@code MATERIAL<TAB>atlas<TAB>sprite}) into an immutable {@link EnumMap}. */
    public static Map<Material, SpriteRef> parseTsv(String content) {
        if (content.isBlank()) return Map.of();
        try (BufferedReader reader = new BufferedReader(new java.io.StringReader(content))) {
            return parseReader(reader);
        } catch (IOException ex) {
            return Map.of();
        }
    }

    static boolean isAirMaterial(Material material) {
        return material == Material.AIR || material == Material.CAVE_AIR || material == Material.VOID_AIR;
    }

    private static @Nullable Material matchVanillaMaterial(String rawId) {
        Material mat = matchMaterial(rawId);
        return (mat != null && !isAirMaterial(mat)) ? mat : null;
    }

    private static String normalizeEnumName(String raw) {
        int len = raw.length();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            sb.append((c == '-' || c == ' ') ? '_' : Character.toUpperCase(c));
        }
        return sb.toString();
    }

    private static @Nullable SpriteRef deriveFallback(Material material) {
        String lower = material.name().toLowerCase(Locale.ROOT);
        if (!Key.parseable("minecraft:" + lower)) return null;
        if (material.isBlock()) {
            return new SpriteRef(SpriteRef.ATLAS_BLOCKS, Key.key("minecraft", "block/" + lower));
        }
        return new SpriteRef(SpriteRef.ATLAS_ITEMS, Key.key("minecraft", "item/" + lower));
    }

    private static Map<Material, Component> prebuildComponents(Map<Material, SpriteRef> refs) {
        if (refs.isEmpty()) return Map.of();
        EnumMap<Material, Component> out = new EnumMap<>(Material.class);
        for (var entry : refs.entrySet()) {
            out.put(entry.getKey(), entry.getValue().toComponent());
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<Material, SpriteRef> loadBundledTable() {
        ClassLoader cl = VanillaSpriteTable.class.getClassLoader();
        try (InputStream in = cl != null ? cl.getResourceAsStream(RESOURCE_PATH) : null) {
            if (in == null) {
                LOGGER.warn("Bundled MC 26.3 sprite table missing from classpath: {}", RESOURCE_PATH);
                return Map.of();
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                return parseReader(reader);
            }
        } catch (IOException ex) {
            LOGGER.warn("Failed to load bundled MC 26.3 sprite table {}", RESOURCE_PATH, ex);
            return Map.of();
        }
    }

    private static Map<Material, SpriteRef> parseReader(BufferedReader reader) throws IOException {
        EnumMap<Material, SpriteRef> map = new EnumMap<>(Material.class);
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.charAt(0) == '#') continue;
            int tab1 = trimmed.indexOf('\t');
            if (tab1 <= 0) continue;
            int tab2 = trimmed.indexOf('\t', tab1 + 1);
            if (tab2 <= tab1 + 1 || tab2 >= trimmed.length() - 1) continue;
            Material mat = Material.getMaterial(trimmed.substring(0, tab1).strip().toUpperCase(Locale.ROOT));
            if (mat == null || isAirMaterial(mat)) continue;
            String atlas = trimmed.substring(tab1 + 1, tab2).strip();
            String sprite = trimmed.substring(tab2 + 1).strip();
            SpriteRef ref = SpriteRef.parse(atlas + "|" + sprite);
            if (ref != null) map.put(mat, ref);
        }
        return map.isEmpty() ? Map.of() : Collections.unmodifiableMap(map);
    }
}
