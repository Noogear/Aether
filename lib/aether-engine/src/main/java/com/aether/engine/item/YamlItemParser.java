package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import net.kyori.adventure.key.Key;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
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

    private static final Set<String> RESERVED_NORMALIZED = Set.of(
            "material", "item", "amount",
            "name", "itemname", "lore",
            "skulltexture", "skullsignature", "color", "enchantments",
            "hidetooltip", "glint", "custommodeldata", "cooldown",
            "removecomponents", "components"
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
        Map<String, String> keyMap = indexAdaptiveKeys(section, diagnostics);
        String itemKey = keyMap.get("item");
        String itemRaw = itemKey != null ? section.string(itemKey, "").strip() : "";
        String customItemId = itemRaw.isEmpty() ? null : itemRaw.toLowerCase(Locale.ROOT);
        String matKey = keyMap.get("material");
        boolean explicitBase = customItemId != null || (matKey != null && !section.string(matKey, "").strip().isEmpty());
        String amountKey = keyMap.get("amount");
        boolean explicitAmount = amountKey != null;
        Material mat = parseMaterial(section, matKey, customItemId, options, diagnostics);
        int amount = amountKey != null ? diagnostics.requireIntInRange(section, amountKey, 1, 99, 1) : 1;
        ItemSpec.TextPart text = parseText(section, keyMap);
        Map<String, Object> rawComponents = new LinkedHashMap<>();
        Map<String, String> diagPaths = new LinkedHashMap<>();
        collectTopLevelComponents(section, options.ignoredKeys(), rawComponents, diagPaths, diagnostics);
        lowerShorthandComponents(section, keyMap, rawComponents, diagPaths, diagnostics);
        lowerVisualAndEnchantShorthands(section, keyMap, rawComponents, diagPaths, diagnostics);
        String compsKey = keyMap.get("components");
        if (compsKey != null) collectExplicitComponents(section.section(compsKey), rawComponents, diagPaths);
        applyHideTooltipSugar(section, keyMap, rawComponents, diagPaths);
        List<String> removeComponents = parseRemoveComponents(section, keyMap.get("removecomponents"));
        NativeItemComponents.CompiledPatch patch = NativeItemComponents.compilePatch(
                rawComponents, removeComponents, diagnostics, section, diagPaths
        );
        if (mat == null || diagnostics.errorCount() > errorsBefore) return null;
        return ItemSpec.precompiled(mat, customItemId, amount, explicitBase, explicitAmount, text, rawComponents, removeComponents, patch);
    }

    private static Map<String, String> indexAdaptiveKeys(YamlSection section, ConfigDiagnostics diagnostics) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String key : section.keys()) {
            String norm = YamlCodec.normalizeKey(key);
            String prev = out.putIfAbsent(norm, key);
            if (prev != null && !prev.equals(key)) {
                diagnostics.error(section, key, "Duplicate item key '" + key + "' conflicts with '" + prev + "'");
            }
        }
        return out;
    }

    private static @Nullable Material parseMaterial(
            YamlSection s, @Nullable String matKey, @Nullable String customItemId,
            ParseOptions options, ConfigDiagnostics diagnostics
    ) {
        String raw = matKey != null ? s.string(matKey, "").strip() : "";
        if (raw.isEmpty()) {
            if (customItemId != null || options.allowImplicitBase()) return Material.PAPER;
            if (options.defaultMaterial() != null) return options.defaultMaterial();
            diagnostics.error(s, matKey != null ? matKey : "material", "Item requires 'material' or 'item'");
            return null;
        }
        Material mat = matchMaterialAdaptive(raw);
        if (mat == null || (mat == Material.AIR && !options.allowAir())) {
            diagnostics.error(s, matKey, "Unknown or non-item material '" + raw + "'");
            return null;
        }
        return mat;
    }

    private static final Map<String, Material> NORMALIZED_MATERIALS = buildNormalizedMaterials();

    private static Map<String, Material> buildNormalizedMaterials() {
        EnumSet<Material> all = EnumSet.allOf(Material.class);
        Map<String, Material> map = new HashMap<>(all.size() * 2);
        for (Material mat : all) {
            if (!mat.isLegacy()) map.putIfAbsent(YamlCodec.normalizeKey(mat.name()), mat);
        }
        return Map.copyOf(map);
    }

    private static @Nullable Material matchMaterialAdaptive(String raw) {
        String upper = raw.toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        Material direct = Material.matchMaterial(upper);
        if (direct != null) return direct;
        return NORMALIZED_MATERIALS.get(YamlCodec.normalizeKey(raw));
    }

    private static ItemSpec.TextPart parseText(YamlSection s, Map<String, String> keyMap) {
        String nameKey = keyMap.get("name"), itemNameKey = keyMap.get("itemname"), loreKey = keyMap.get("lore");
        String nameRaw = nameKey != null ? s.string(nameKey, "") : null;
        String itemNameRaw = itemNameKey != null ? s.string(itemNameKey, "") : null;
        return ItemSpec.TextPart.compile(nameRaw, itemNameRaw, loreKey != null ? s.stringList(loreKey) : List.of());
    }

    private static void collectTopLevelComponents(
            YamlSection section, Set<String> ignoredKeys, Map<String, Object> out,
            Map<String, String> diagPaths, ConfigDiagnostics diagnostics
    ) {
        boolean registryReady = NativeItemComponents.isRegistryReady();
        for (String key : section.keys()) {
            String norm = YamlCodec.normalizeKey(key);
            if (RESERVED_NORMALIZED.contains(norm) || isIgnoredKey(norm, ignoredKeys)) continue;
            Object rawVal = section.rawValue(key);
            if (rawVal == null) continue;
            if (registryReady && !NativeItemComponents.isKnownComponentKey(key)) {
                diagnostics.error(section, key, "Unknown item property or data component '" + key + "'");
                continue;
            }
            putCanonical(out, diagPaths, key, rawVal, key);
        }
    }

    private static boolean isIgnoredKey(String normKey, Set<String> ignoredKeys) {
        for (String ignored : ignoredKeys) {
            if (YamlCodec.normalizeKey(ignored).equals(normKey)) return true;
        }
        return false;
    }

    private static void lowerShorthandComponents(
            YamlSection s, Map<String, String> keyMap, Map<String, Object> out,
            Map<String, String> diagPaths, ConfigDiagnostics diagnostics
    ) {
        String glintKey = keyMap.get("glint");
        if (glintKey != null) {
            out.put("minecraft:enchantment_glint_override", s.boolValue(glintKey, false));
            diagPaths.put("minecraft:enchantment_glint_override", glintKey);
        }
        String cmdKey = keyMap.get("custommodeldata");
        if (cmdKey != null) {
            Object raw = s.rawValue(cmdKey);
            if (raw instanceof Number num) out.put("minecraft:custom_model_data", Map.of("floats", List.of(num)));
            else if (raw != null) out.put("minecraft:custom_model_data", raw);
            diagPaths.put("minecraft:custom_model_data", cmdKey);
        }
        String cdKey = keyMap.get("cooldown");
        if (cdKey != null) {
            YamlSection cd = s.section(cdKey);
            double sec = diagnostics.requireDoubleInRange(cd, "seconds", 0.05D, 86_400.0D, 0.05D);
            Key group = parseOptionalKey(cd, "group", diagnostics);
            Map<String, Object> map = new LinkedHashMap<>(2);
            map.put("seconds", sec);
            if (group != null) map.put("cooldown_group", group.asString());
            out.put("minecraft:use_cooldown", map);
            diagPaths.put("minecraft:use_cooldown", cdKey);
        }
    }

    private static void lowerVisualAndEnchantShorthands(
            YamlSection s, Map<String, String> keyMap, Map<String, Object> out,
            Map<String, String> diagPaths, ConfigDiagnostics diagnostics
    ) {
        String colorKey = keyMap.get("color");
        Integer rgb = colorKey != null ? parseOptionalHexRgb(s, colorKey, diagnostics) : null;
        if (rgb != null) {
            out.put("minecraft:dyed_color", rgb);
            diagPaths.put("minecraft:dyed_color", colorKey);
        }
        String skullKey = keyMap.get("skulltexture"), sigKey = keyMap.get("skullsignature");
        String skull = skullKey != null ? s.string(skullKey, "").strip() : "";
        String skullSig = sigKey != null ? s.string(sigKey, "").strip() : "";
        if (!skull.isEmpty()) {
            Map<String, Object> texProp = skullSig.isEmpty()
                    ? Map.of("name", "textures", "value", skull)
                    : Map.of("name", "textures", "value", skull, "signature", skullSig);
            out.put("minecraft:profile", Map.of("properties", List.of(texProp)));
            diagPaths.put("minecraft:profile", skullKey);
        } else if (!skullSig.isEmpty()) {
            diagnostics.error(s, sigKey, "'skull-signature' requires 'skull-texture'");
        }
        String enchKey = keyMap.get("enchantments");
        Map<String, Object> enchants = enchKey != null ? parseEnchantments(s.section(enchKey), diagnostics) : Map.of();
        if (!enchants.isEmpty()) {
            out.put("minecraft:enchantments", enchants);
            diagPaths.put("minecraft:enchantments", enchKey);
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
            YamlSection s, Map<String, String> keyMap, Map<String, Object> out, Map<String, String> diagPaths
    ) {
        String hideKey = keyMap.get("hidetooltip");
        if (hideKey == null || !s.boolValue(hideKey, false)) return;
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
            diagPaths.put("minecraft:tooltip_display", hideKey);
        }
    }

    private static List<String> parseRemoveComponents(YamlSection s, @Nullable String removeKey) {
        List<String> raw = removeKey != null ? s.stringList(removeKey) : List.of();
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
