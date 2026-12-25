package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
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

    private static final boolean HAS_NATIVE_CODECS =
            YamlItemParser.class.getClassLoader().getResource("com/mojang/serialization/DynamicOps.class") != null;
    private static final YamlCodec<Integer> AMOUNT_CODEC = YamlCodec.intRange(1, 99);
    private static final Map<String, Material> NORMALIZED_MATERIALS = buildNormalizedMaterials();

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
        YamlFieldReader r = m.reader(diagnostics);
        r.allowAll(options.ignoredKeys());
        String customItemId = ItemSpec.normalizeCustomItemId(r.optNullable("item", YamlCodec.STRING));
        String matKey = r.rawKey("material");
        String matRaw = r.opt("material", YamlCodec.STRING, "").strip();
        boolean explicitBase = customItemId != null || !matRaw.isEmpty();
        boolean explicitAmount = r.has("amount");
        int amount = r.opt("amount", AMOUNT_CODEC, 1);
        Material mat = parseMaterial(m, matKey, matRaw, customItemId, options, diagnostics);
        ItemSpec.TextPart text = parseText(r);
        Map<String, Object> rawComponents = new LinkedHashMap<>();
        Map<String, String> diagPaths = new LinkedHashMap<>();
        List<String> removeComponents = collectAllComponents(r, rawComponents, diagPaths);
        if (!HAS_NATIVE_CODECS) {
            return (mat == null || r.hasErrors()) ? null
                    : ItemSpec.fromParsed(mat, customItemId, amount, explicitBase, explicitAmount, text, rawComponents, removeComponents);
        }
        NativeItemComponents.CompiledPatch patch = NativeItemComponents.compilePatchTrusted(
                rawComponents, removeComponents, diagnostics, m, diagPaths
        );
        if (mat == null || r.hasErrors()) return null;
        return ItemSpec.precompiled(mat, customItemId, amount, explicitBase, explicitAmount, text, rawComponents, removeComponents, patch);
    }

    private static List<String> collectAllComponents(
            YamlFieldReader r, Map<String, Object> rawComponents, Map<String, String> diagPaths
    ) {
        Map<String, Object> shorthandComponents = new LinkedHashMap<>();
        Map<String, String> shorthandDiagPaths = new LinkedHashMap<>();
        ItemShorthandLowerer.lowerBasicShorthands(r, shorthandComponents, shorthandDiagPaths);
        ItemShorthandLowerer.lowerVisualAndEnchantShorthands(r, shorthandComponents, shorthandDiagPaths);
        YamlNode.Mapping explicitCompMap = r.optMapping("components");
        String hideTooltipKey = r.rawKey("hide-tooltip");
        Boolean hideTooltip = r.optNullable("hide-tooltip", YamlCodec.BOOL);
        List<String> removeComponents = ItemShorthandLowerer.parseRemoveComponents(r);
        collectTopLevelComponents(r, rawComponents, diagPaths);
        rawComponents.putAll(shorthandComponents);
        diagPaths.putAll(shorthandDiagPaths);
        if (explicitCompMap != null) collectExplicitComponents(explicitCompMap, rawComponents, diagPaths);
        ItemShorthandLowerer.applyHideTooltipSugar(hideTooltipKey, hideTooltip, rawComponents, diagPaths);
        return removeComponents;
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

    static @Nullable Material matchMaterialAdaptive(String raw) {
        if (raw.regionMatches(true, 0, "minecraft:", 0, 10)) raw = raw.substring(10);
        if (raw.indexOf(':') >= 0) return null;
        String upper = raw.toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        Material direct = Material.matchMaterial(upper);
        if (direct != null) return direct;
        return NORMALIZED_MATERIALS.get(YamlCodec.normalizeKey(raw));
    }

    private static ItemSpec.TextPart parseText(YamlFieldReader r) {
        String nameRaw = r.optNullable("name", YamlCodec.STRING);
        String itemNameRaw = r.optNullable("item-name", YamlCodec.STRING);
        List<String> lore = r.opt("lore", YamlCodec.STRING_LIST, List.of());
        return ItemSpec.TextPart.compile(nameRaw, itemNameRaw, lore);
    }

    private static void collectTopLevelComponents(
            YamlFieldReader r, Map<String, Object> out, Map<String, String> diagPaths
    ) {
        YamlNode.Mapping m = r.mapping();
        ConfigDiagnostics diagnostics = r.diagnostics();
        Boolean registryReady = null;
        for (var entry : r.unconsumedEntries().entrySet()) {
            String key = entry.getKey();
            String trimmed = key.strip();
            boolean removal = trimmed.startsWith("!");
            String body = removal ? trimmed.substring(1).strip() : trimmed;
            if (registryReady == null) registryReady = HAS_NATIVE_CODECS && NativeItemComponents.isRegistryReady();
            if (registryReady) {
                String canonical = NativeItemComponents.resolveCanonicalKnownKey(body);
                if (canonical == null) {
                    String hint = ConfigDiagnostics.closestMatch(key, r.declaredKeys());
                    String msg = hint != null
                            ? "Unknown item property or data component '" + key + "'. Did you mean '" + hint + "'?"
                            : "Unknown item property or data component '" + key + "'";
                    diagnostics.error(m, key, msg);
                    continue;
                }
                String stored = removal ? "!" + canonical : canonical;
                out.put(stored, entry.getValue().rawValue());
                diagPaths.put(stored, key);
            } else {
                putCanonicalTrimmed(out, diagPaths, trimmed, removal, body, entry.getValue().rawValue(), key);
            }
        }
    }

    private static void collectExplicitComponents(
            YamlNode.Mapping compMap, Map<String, Object> out, Map<String, String> diagPaths
    ) {
        if (compMap.isEmpty()) return;
        for (var entry : compMap.entries().entrySet()) {
            String rawKey = entry.getKey();
            String trimmed = rawKey.strip();
            boolean removal = trimmed.startsWith("!");
            String body = removal ? trimmed.substring(1).strip() : trimmed;
            putCanonicalTrimmed(out, diagPaths, trimmed, removal, body, entry.getValue().rawValue(), "components." + rawKey);
        }
    }

    private static void putCanonicalTrimmed(
            Map<String, Object> out, Map<String, String> diagPaths,
            String trimmed, boolean removal, String body, Object rawVal, String diagPath
    ) {
        Key key = ItemShorthandLowerer.normalizeTrimmedComponentKey(body);
        String canonical = key != null ? (removal ? "!" + key.asString() : key.asString()) : trimmed;
        out.put(canonical, rawVal);
        diagPaths.put(canonical, diagPath);
    }
}
