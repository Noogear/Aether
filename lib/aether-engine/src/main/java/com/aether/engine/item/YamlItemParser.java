package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import com.aether.core.config.YamlSection;
import net.kyori.adventure.key.Key;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Pure, stateless, line-aware YAML item parser compiling a {@link YamlNode.Mapping} or
 * {@link YamlSection} into an immutable {@link ItemSpec}. Lowers ergonomic shorthands via
 * {@link ItemShorthandLowerer} and arbitrary MC 26.3+ data components into one Mojang
 * {@code DataComponentPatch}.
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

    private static final YamlCodec<Integer> AMOUNT_CODEC = YamlCodec.intRange(1, 99);
    private static final Map<String, Material> NORMALIZED_MATERIALS = buildNormalizedMaterials();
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
        return codec().decodeOrThrow(section);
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
                return parseMapping(mapping, diagnostics, options);
            }
            diagnostics.error(node.span(), node.path(), "Expected YAML item mapping");
            return null;
        };
    }

    /** Parses an {@link ItemSpec} with explicit {@link ParseOptions} (e.g. from declarative view parsers). */
    public static @Nullable ItemSpec parse(YamlSection section, ConfigDiagnostics diagnostics, ParseOptions options) {
        Objects.requireNonNull(section, "section");
        Objects.requireNonNull(diagnostics, "diagnostics");
        Objects.requireNonNull(options, "options");
        return parseMapping(section.asNode(), diagnostics, options);
    }

    private static @Nullable ItemSpec parseMapping(
            YamlNode.Mapping m, ConfigDiagnostics diagnostics, ParseOptions options
    ) {
        int errorsBefore = diagnostics.errorCount();
        Map<String, String> keyMap = m.indexAdaptiveKeys(diagnostics);
        String itemKey = keyMap.get("item");
        String itemRaw = itemKey != null ? decodeTrimmedString(m, itemKey, diagnostics) : "";
        String customItemId = itemRaw.isEmpty() ? null : itemRaw.toLowerCase(Locale.ROOT);
        String matKey = keyMap.get("material");
        String matRaw = matKey != null ? decodeTrimmedString(m, matKey, diagnostics) : "";
        boolean explicitBase = customItemId != null || !matRaw.isEmpty();
        String amountKey = keyMap.get("amount");
        boolean explicitAmount = amountKey != null;
        Material mat = parseMaterial(m, matKey, matRaw, customItemId, options, diagnostics);
        int amount = parseAmount(m, amountKey, diagnostics);
        ItemSpec.TextPart text = parseText(m, keyMap, diagnostics);
        Map<String, Object> rawComponents = new LinkedHashMap<>();
        Map<String, String> diagPaths = new LinkedHashMap<>();
        collectTopLevelComponents(m, options.ignoredKeys(), rawComponents, diagPaths, diagnostics);
        ItemShorthandLowerer.lowerBasicShorthands(m, keyMap, rawComponents, diagPaths, diagnostics);
        ItemShorthandLowerer.lowerVisualAndEnchantShorthands(m, keyMap, rawComponents, diagPaths, diagnostics);
        String compsKey = keyMap.get("components");
        if (compsKey != null && m.child(compsKey) instanceof YamlNode.Mapping compMap) {
            collectExplicitComponents(compMap, rawComponents, diagPaths);
        }
        ItemShorthandLowerer.applyHideTooltipSugar(m, keyMap, rawComponents, diagPaths, diagnostics);
        List<String> removeComponents = ItemShorthandLowerer.parseRemoveComponents(m, keyMap.get("removecomponents"), diagnostics);
        NativeItemComponents.CompiledPatch patch = NativeItemComponents.compilePatch(
                rawComponents, removeComponents, diagnostics, m, diagPaths
        );
        if (mat == null || diagnostics.errorCount() > errorsBefore) return null;
        return ItemSpec.precompiled(mat, customItemId, amount, explicitBase, explicitAmount, text, rawComponents, removeComponents, patch);
    }

    private static int parseAmount(YamlNode.Mapping m, @Nullable String amountKey, ConfigDiagnostics diagnostics) {
        if (amountKey == null) return 1;
        YamlNode node = m.child(amountKey);
        Integer parsed = node != null ? AMOUNT_CODEC.decode(node, diagnostics) : null;
        return parsed != null ? parsed : 1;
    }

    private static @Nullable Material parseMaterial(
            YamlNode.Mapping m, @Nullable String matKey, String raw, @Nullable String customItemId,
            ParseOptions options, ConfigDiagnostics diagnostics
    ) {
        if (raw.isEmpty()) {
            if (customItemId != null || options.allowImplicitBase()) return Material.PAPER;
            if (options.defaultMaterial() != null) return options.defaultMaterial();
            if (matKey == null) diagnostics.error(m, "material", "Item requires 'material' or 'item'");
            else if (m.child(matKey) instanceof YamlNode.Scalar) {
                diagnostics.error(m, matKey, "Item requires 'material' or 'item'");
            }
            return null;
        }
        Material mat = matchMaterialAdaptive(raw);
        if (mat == null || (mat == Material.AIR && !options.allowAir())) {
            diagnostics.error(m, matKey, "Unknown or non-item material '" + raw + "'");
            return null;
        }
        return mat;
    }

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

    private static ItemSpec.TextPart parseText(
            YamlNode.Mapping m, Map<String, String> keyMap, ConfigDiagnostics diagnostics
    ) {
        String nameKey = keyMap.get("name");
        String itemNameKey = keyMap.get("itemname");
        String loreKey = keyMap.get("lore");
        String nameRaw = nameKey != null ? decodeOptionalString(m, nameKey, diagnostics) : null;
        String itemNameRaw = itemNameKey != null ? decodeOptionalString(m, itemNameKey, diagnostics) : null;
        List<String> lore = List.of();
        if (loreKey != null) {
            YamlNode loreNode = m.child(loreKey);
            List<String> decoded = loreNode != null ? YamlCodec.STRING_LIST.decode(loreNode, diagnostics) : null;
            if (decoded != null) lore = decoded;
        }
        return ItemSpec.TextPart.compile(nameRaw, itemNameRaw, lore);
    }

    private static void collectTopLevelComponents(
            YamlNode.Mapping m, Set<String> ignoredKeys, Map<String, Object> out,
            Map<String, String> diagPaths, ConfigDiagnostics diagnostics
    ) {
        Boolean registryReady = null;
        for (var entry : m.entries().entrySet()) {
            String key = entry.getKey();
            String norm = YamlCodec.normalizeKey(key);
            if (RESERVED_NORMALIZED.contains(norm) || isIgnoredKey(norm, ignoredKeys)) continue;
            if (registryReady == null) registryReady = NativeItemComponents.isRegistryReady();
            if (registryReady && !NativeItemComponents.isKnownComponentKey(key)) {
                diagnostics.error(m, key, "Unknown item property or data component '" + key + "'");
                continue;
            }
            putCanonical(out, diagPaths, key, entry.getValue().rawValue(), key);
        }
    }

    private static boolean isIgnoredKey(String normKey, Set<String> ignoredKeys) {
        for (String ignored : ignoredKeys) {
            if (YamlCodec.normalizeKey(ignored).equals(normKey)) return true;
        }
        return false;
    }

    private static void collectExplicitComponents(
            YamlNode.Mapping compMap, Map<String, Object> out, Map<String, String> diagPaths
    ) {
        if (compMap.isEmpty()) return;
        for (var entry : compMap.entries().entrySet()) {
            putCanonical(out, diagPaths, entry.getKey(), entry.getValue().rawValue(), "components." + entry.getKey());
        }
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

    private static @Nullable String decodeOptionalString(
            YamlNode.Mapping m, String key, ConfigDiagnostics diagnostics
    ) {
        YamlNode node = m.child(key);
        return node != null ? YamlCodec.STRING.decode(node, diagnostics) : null;
    }

    private static String decodeTrimmedString(
            YamlNode.Mapping m, String key, ConfigDiagnostics diagnostics
    ) {
        String val = decodeOptionalString(m, key, diagnostics);
        return val != null ? val.strip() : "";
    }
}
