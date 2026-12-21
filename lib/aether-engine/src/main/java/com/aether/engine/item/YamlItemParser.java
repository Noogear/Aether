package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import net.kyori.adventure.key.Key;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure, stateless, line-aware YAML item parser compiling a {@link YamlSection} into an immutable
 * {@link ItemSpec}. Lowers all ergonomic shorthands ({@code color}, {@code skull-texture},
 * {@code enchantments}, {@code glint}, {@code hide-tooltip}, {@code custom-model-data},
 * {@code cooldown}) and arbitrary MC 26.3+ components into a single Mojang {@code DataComponentPatch}.
 */
public final class YamlItemParser {

    /** Immutable parsing options supporting menu-specific keys, implicit overlays, and air slots. */
    public record ParseOptions(
            @Nullable Material defaultMaterial,
            Set<String> ignoredKeys,
            boolean allowImplicitBase,
            boolean allowAir
    ) {
        public static final ParseOptions DEFAULT = new ParseOptions(null, Set.of(), false, false);

        public ParseOptions(@Nullable Material defaultMaterial, Set<String> ignoredKeys) {
            this(defaultMaterial, ignoredKeys, false, false);
        }

        public ParseOptions {
            ignoredKeys = Set.copyOf(Objects.requireNonNull(ignoredKeys, "ignoredKeys"));
        }
    }

    private static final Set<String> RESERVED_KEYS = Set.of(
            "material", "item", "amount",
            "name", "item-name", "lore",
            "skull-texture", "skull-signature", "color", "enchantments",
            "hide-tooltip", "glint", "custom-model-data", "cooldown",
            "remove-components", "components"
    );

    private YamlItemParser() {}

    /** Parses an {@link ItemSpec}, throwing {@link ConfigDiagnostics.ValidationException} on any error. */
    public static ItemSpec parse(YamlSection section) {
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        ItemSpec spec = parse(section, diagnostics, ParseOptions.DEFAULT);
        diagnostics.throwIfErrors(section.sourceName());
        return Objects.requireNonNull(spec);
    }

    /** Parses an {@link ItemSpec} collecting all schema and Mojang Codec errors into {@code diagnostics}. */
    public static @Nullable ItemSpec parse(YamlSection section, ConfigDiagnostics diagnostics) {
        return parse(section, diagnostics, ParseOptions.DEFAULT);
    }

    /** Returns a composable {@link YamlCodec} decoding {@link ItemSpec} with default options. */
    public static YamlCodec<ItemSpec> codec() {
        return codec(ParseOptions.DEFAULT);
    }

    /** Returns a composable {@link YamlCodec} decoding {@link ItemSpec} with explicit {@link ParseOptions}. */
    public static YamlCodec<ItemSpec> codec(ParseOptions options) {
        Objects.requireNonNull(options, "options");
        return (node, diagnostics) -> {
            if (node instanceof YamlNode.Mapping mapping) {
                return parse(mapping.section(), diagnostics, options);
            }
            diagnostics.error(node.span(), node.path(), "Expected YAML item mapping");
            return null;
        };
    }

    /** Parses an {@link ItemSpec} with explicit {@link ParseOptions} (e.g. from {@code MenuTemplate}). */
    public static @Nullable ItemSpec parse(YamlSection section, ConfigDiagnostics diagnostics, ParseOptions options) {
        Objects.requireNonNull(section, "section");
        Objects.requireNonNull(diagnostics, "diagnostics");
        Objects.requireNonNull(options, "options");
        int errorsBefore = diagnostics.errorCount();
        String itemRaw = section.string("item", "").strip();
        String customItemId = itemRaw.isEmpty() ? null : itemRaw.toLowerCase(Locale.ROOT);
        boolean explicitBase = customItemId != null || !section.string("material", "").strip().isEmpty();
        boolean explicitAmount = section.contains("amount");
        Material mat = parseMaterial(section, customItemId, options, diagnostics);
        int amount = diagnostics.requireIntInRange(section, "amount", 1, 99, 1);
        ItemSpec.TextPart text = parseText(section);
        Map<String, Object> rawComponents = new LinkedHashMap<>();
        Map<String, String> diagPaths = new LinkedHashMap<>();
        collectTopLevelComponents(section, options.ignoredKeys(), rawComponents, diagPaths, diagnostics);
        lowerShorthandComponents(section, rawComponents, diagPaths, diagnostics);
        lowerVisualAndEnchantShorthands(section, rawComponents, diagPaths, diagnostics);
        collectExplicitComponents(section.section("components"), rawComponents, diagPaths);
        applyHideTooltipSugar(section, rawComponents, diagPaths);
        List<String> removeComponents = parseRemoveComponents(section);
        NativeItemComponents.CompiledPatch patch = NativeItemComponents.compilePatch(
                rawComponents, removeComponents, diagnostics, section, diagPaths
        );
        if (mat == null || diagnostics.errorCount() > errorsBefore) return null;
        return ItemSpec.precompiled(mat, customItemId, amount, explicitBase, explicitAmount, text, rawComponents, removeComponents, patch);
    }

    private static @Nullable Material parseMaterial(
            YamlSection s, @Nullable String customItemId, ParseOptions options, ConfigDiagnostics diagnostics
    ) {
        String raw = s.string("material", "").strip();
        if (raw.isEmpty()) {
            if (customItemId != null || options.allowImplicitBase()) return Material.PAPER;
            if (options.defaultMaterial() != null) return options.defaultMaterial();
            diagnostics.error(s, "material", "Item requires 'material' or 'item'");
            return null;
        }
        Material mat = Material.matchMaterial(raw.toUpperCase(Locale.ROOT));
        if (mat == null || (mat == Material.AIR && !options.allowAir())) {
            diagnostics.error(s, "material", "Unknown or non-item material '" + raw + "'");
            return null;
        }
        return mat;
    }

    private static ItemSpec.TextPart parseText(YamlSection s) {
        String nameRaw = s.contains("name") ? s.string("name", "") : null;
        String itemNameRaw = s.contains("item-name") ? s.string("item-name", "") : null;
        return ItemSpec.TextPart.compile(nameRaw, itemNameRaw, s.stringList("lore"));
    }

    private static void collectTopLevelComponents(
            YamlSection section, Set<String> ignoredKeys, Map<String, Object> out,
            Map<String, String> diagPaths, ConfigDiagnostics diagnostics
    ) {
        boolean registryReady = NativeItemComponents.isRegistryReady();
        for (String key : section.keys()) {
            if (RESERVED_KEYS.contains(key) || ignoredKeys.contains(key)) continue;
            Object rawVal = section.rawValue(key);
            if (rawVal == null) continue;
            if (registryReady && !NativeItemComponents.isKnownComponentKey(key)) {
                diagnostics.error(section, key, "Unknown item property or data component '" + key + "'");
                continue;
            }
            putCanonical(out, diagPaths, key, rawVal, key);
        }
    }

    private static void lowerShorthandComponents(
            YamlSection s, Map<String, Object> out, Map<String, String> diagPaths,
            ConfigDiagnostics diagnostics
    ) {
        if (s.contains("glint")) {
            out.put("minecraft:enchantment_glint_override", s.boolValue("glint", false));
            diagPaths.put("minecraft:enchantment_glint_override", "glint");
        }
        if (s.contains("custom-model-data")) {
            Object raw = s.rawValue("custom-model-data");
            if (raw instanceof Number num) out.put("minecraft:custom_model_data", Map.of("floats", List.of(num)));
            else if (raw != null) out.put("minecraft:custom_model_data", raw);
            diagPaths.put("minecraft:custom_model_data", "custom-model-data");
        }
        if (s.contains("cooldown")) {
            YamlSection cd = s.section("cooldown");
            double sec = diagnostics.requireDoubleInRange(cd, "seconds", 0.05D, 86_400.0D, 0.05D);
            Key group = parseOptionalKey(cd, "group", diagnostics);
            Map<String, Object> map = new LinkedHashMap<>(2);
            map.put("seconds", sec);
            if (group != null) map.put("cooldown_group", group.asString());
            out.put("minecraft:use_cooldown", map);
            diagPaths.put("minecraft:use_cooldown", "cooldown");
        }
    }

    private static void lowerVisualAndEnchantShorthands(
            YamlSection s, Map<String, Object> out, Map<String, String> diagPaths,
            ConfigDiagnostics diagnostics
    ) {
        Integer rgb = parseOptionalHexRgb(s, "color", diagnostics);
        if (rgb != null) {
            out.put("minecraft:dyed_color", rgb);
            diagPaths.put("minecraft:dyed_color", "color");
        }
        String skull = s.string("skull-texture", "").strip();
        String skullSig = s.string("skull-signature", "").strip();
        if (!skull.isEmpty()) {
            Map<String, Object> texProp = skullSig.isEmpty()
                    ? Map.of("name", "textures", "value", skull)
                    : Map.of("name", "textures", "value", skull, "signature", skullSig);
            out.put("minecraft:profile", Map.of("properties", List.of(texProp)));
            diagPaths.put("minecraft:profile", "skull-texture");
        } else if (!skullSig.isEmpty()) {
            diagnostics.error(s, "skull-signature", "'skull-signature' requires 'skull-texture'");
        }
        Map<String, Object> enchants = parseEnchantments(s.section("enchantments"), diagnostics);
        if (!enchants.isEmpty()) {
            out.put("minecraft:enchantments", enchants);
            diagPaths.put("minecraft:enchantments", "enchantments");
        }
    }

    private static void collectExplicitComponents(
            YamlSection compSec, Map<String, Object> out, Map<String, String> diagPaths
    ) {
        if (compSec.isEmpty()) return;
        for (String key : compSec.keys()) {
            Object rawVal = compSec.rawValue(key);
            if (rawVal != null) putCanonical(out, diagPaths, key, rawVal, "components." + key);
        }
    }

    private static void applyHideTooltipSugar(
            YamlSection s, Map<String, Object> out, Map<String, String> diagPaths
    ) {
        if (!s.boolValue("hide-tooltip", false)) return;
        Object existing = out.get("minecraft:tooltip_display");
        if (existing instanceof Map<?, ?> map) {
            Map<String, Object> merged = new LinkedHashMap<>(map.size() + 1);
            for (var entry : map.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) merged.put(entry.getKey().toString(), entry.getValue());
            }
            merged.putIfAbsent("hide_tooltip", Boolean.TRUE);
            out.put("minecraft:tooltip_display", merged);
        } else if (existing == null) {
            out.put("minecraft:tooltip_display", Map.of("hide_tooltip", Boolean.TRUE));
            diagPaths.put("minecraft:tooltip_display", "hide-tooltip");
        }
    }

    private static List<String> parseRemoveComponents(YamlSection s) {
        List<String> raw = s.stringList("remove-components");
        if (raw.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(raw.size());
        for (int i = 0, n = raw.size(); i < n; i++) {
            String item = raw.get(i).strip();
            if (item.isEmpty()) continue;
            Key key = NativeItemComponents.normalizeComponentKey(item);
            out.add(key != null ? key.asString() : item);
        }
        return List.copyOf(out);
    }

    private static void putCanonical(
            Map<String, Object> out, Map<String, String> diagPaths,
            String rawKey, Object rawVal, String diagPath
    ) {
        String trimmed = rawKey.strip();
        boolean removal = trimmed.startsWith("!");
        Key key = NativeItemComponents.normalizeComponentKey(removal ? trimmed.substring(1) : trimmed);
        String canonical = key != null ? (removal ? "!" + key.asString() : key.asString()) : trimmed;
        out.put(canonical, rawVal);
        diagPaths.put(canonical, diagPath);
    }

    private static Map<String, Object> parseEnchantments(YamlSection enchSec, ConfigDiagnostics diagnostics) {
        if (enchSec.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        for (String rawKey : enchSec.keys()) {
            Key parsed = parseKeyString(rawKey);
            if (parsed == null) {
                diagnostics.error(enchSec, rawKey, "Invalid enchantment key '" + rawKey + "'");
                continue;
            }
            out.put(parsed.asString(), diagnostics.requireIntInRange(enchSec, rawKey, 1, 255, 1));
        }
        return out;
    }

    private static @Nullable Key parseOptionalKey(YamlSection s, String path, ConfigDiagnostics diagnostics) {
        if (!s.contains(path)) return null;
        String raw = s.string(path, "").strip();
        Key key = parseKeyString(raw);
        if (key == null) diagnostics.error(s, path, "Invalid namespaced key '" + raw + "'");
        return key;
    }

    private static @Nullable Key parseKeyString(String raw) {
        if (raw.isEmpty()) return null;
        String normalized = raw.toLowerCase(Locale.ROOT);
        int colon = normalized.indexOf(':');
        String ns = colon > 0 ? normalized.substring(0, colon) : "minecraft";
        String val = colon > 0 ? normalized.substring(colon + 1) : normalized;
        return (Key.parseableNamespace(ns) && Key.parseableValue(val)) ? Key.key(ns, val) : null;
    }

    private static @Nullable Integer parseOptionalHexRgb(YamlSection s, String path, ConfigDiagnostics diagnostics) {
        if (!s.contains(path)) return null;
        String raw = s.string(path, "").strip();
        String hex = raw.startsWith("#") ? raw.substring(1) : raw;
        if (hex.length() != 6) {
            diagnostics.error(s, path, "Expected 6-digit hex color '#RRGGBB', got '" + raw + "'");
            return null;
        }
        try {
            return Integer.parseInt(hex, 16);
        } catch (NumberFormatException ex) {
            diagnostics.error(s, path, "Invalid hex color '" + raw + "'");
            return null;
        }
    }
}
