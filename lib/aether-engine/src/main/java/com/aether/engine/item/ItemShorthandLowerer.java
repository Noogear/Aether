package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlNode;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Package-private shorthand lowerer translating ergonomic item YAML keys ({@code glint},
 * {@code custom-model-data}, {@code cooldown}, {@code color}, {@code skull-texture},
 * {@code enchantments}, {@code hide-tooltip}, {@code remove-components}) into canonical MC 26.3
 * data component entries backed by {@link YamlNode} and {@link YamlCodec}.
 */
final class ItemShorthandLowerer {

    private static final YamlCodec<Double> COOLDOWN_SECONDS = YamlCodec.doubleRange(0.05D, 86_400.0D);
    private static final YamlCodec<Integer> ENCHANT_LEVEL = YamlCodec.intRange(1, 255);

    private ItemShorthandLowerer() {}

    static void lowerBasicShorthands(
            YamlNode.Mapping m, Map<String, String> keyMap, Map<String, Object> out,
            Map<String, String> diagPaths, ConfigDiagnostics diagnostics
    ) {
        String glintKey = keyMap.get("glint");
        if (glintKey != null) {
            Boolean glint = decodeChild(m, glintKey, YamlCodec.BOOL, diagnostics);
            if (glint != null) {
                out.put("minecraft:enchantment_glint_override", glint);
                diagPaths.put("minecraft:enchantment_glint_override", glintKey);
            }
        }
        String cmdKey = keyMap.get("custommodeldata");
        if (cmdKey != null) {
            YamlNode cmdNode = m.child(cmdKey);
            if (cmdNode != null) {
                Object raw = cmdNode.rawValue();
                if (raw instanceof Number num) out.put("minecraft:custom_model_data", Map.of("floats", List.of(num)));
                else out.put("minecraft:custom_model_data", raw);
                diagPaths.put("minecraft:custom_model_data", cmdKey);
            }
        }
        lowerCooldown(m, keyMap.get("cooldown"), out, diagPaths, diagnostics);
    }

    static void lowerVisualAndEnchantShorthands(
            YamlNode.Mapping m, Map<String, String> keyMap, Map<String, Object> out,
            Map<String, String> diagPaths, ConfigDiagnostics diagnostics
    ) {
        String colorKey = keyMap.get("color");
        Integer rgb = colorKey != null ? parseOptionalHexRgb(m, colorKey, diagnostics) : null;
        if (rgb != null) {
            out.put("minecraft:dyed_color", rgb);
            diagPaths.put("minecraft:dyed_color", colorKey);
        }
        lowerSkull(m, keyMap.get("skulltexture"), keyMap.get("skullsignature"), out, diagPaths, diagnostics);
        String enchKey = keyMap.get("enchantments");
        if (enchKey != null && m.child(enchKey) instanceof YamlNode.Mapping enchMap) {
            Map<String, Object> enchants = parseEnchantments(enchMap, diagnostics);
            if (!enchants.isEmpty()) {
                out.put("minecraft:enchantments", enchants);
                diagPaths.put("minecraft:enchantments", enchKey);
            }
        }
    }

    static void applyHideTooltipSugar(
            YamlNode.Mapping m, Map<String, String> keyMap, Map<String, Object> out,
            Map<String, String> diagPaths, ConfigDiagnostics diagnostics
    ) {
        String hideKey = keyMap.get("hidetooltip");
        if (hideKey == null) return;
        Boolean hide = decodeChild(m, hideKey, YamlCodec.BOOL, diagnostics);
        if (!Boolean.TRUE.equals(hide)) return;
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

    static List<String> parseRemoveComponents(
            YamlNode.Mapping m, @Nullable String removeKey, ConfigDiagnostics diagnostics
    ) {
        if (removeKey == null) return List.of();
        List<String> raw = decodeChild(m, removeKey, YamlCodec.STRING_LIST, diagnostics);
        if (raw == null || raw.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(raw.size());
        for (int i = 0, n = raw.size(); i < n; i++) {
            String item = raw.get(i).strip();
            if (item.isEmpty()) continue;
            Key key = NativeItemComponents.normalizeComponentKey(item);
            out.add(key != null ? key.asString() : item);
        }
        return List.copyOf(out);
    }

    private static void lowerCooldown(
            YamlNode.Mapping m, @Nullable String cdKey, Map<String, Object> out,
            Map<String, String> diagPaths, ConfigDiagnostics diagnostics
    ) {
        if (cdKey == null) return;
        YamlNode cdNode = m.child(cdKey);
        if (!(cdNode instanceof YamlNode.Mapping cd)) {
            if (cdNode != null) diagnostics.error(cdNode.span(), cdNode.path(), "Expected YAML mapping for 'cooldown'");
            return;
        }
        YamlNode secNode = cd.childAdaptive("seconds");
        Double parsedSec = secNode != null ? COOLDOWN_SECONDS.decode(secNode, diagnostics) : 0.05D;
        double sec = parsedSec != null ? parsedSec : 0.05D;
        Key group = parseOptionalKey(cd, "group", diagnostics);
        Map<String, Object> map = new LinkedHashMap<>(2);
        map.put("seconds", sec);
        if (group != null) map.put("cooldown_group", group.asString());
        out.put("minecraft:use_cooldown", map);
        diagPaths.put("minecraft:use_cooldown", cdKey);
    }

    private static void lowerSkull(
            YamlNode.Mapping m, @Nullable String skullKey, @Nullable String sigKey,
            Map<String, Object> out, Map<String, String> diagPaths, ConfigDiagnostics diagnostics
    ) {
        String skull = skullKey != null ? readTrimmedString(m, skullKey, diagnostics) : "";
        String skullSig = sigKey != null ? readTrimmedString(m, sigKey, diagnostics) : "";
        if (!skull.isEmpty()) {
            Map<String, Object> texProp = skullSig.isEmpty()
                    ? Map.of("name", "textures", "value", skull)
                    : Map.of("name", "textures", "value", skull, "signature", skullSig);
            out.put("minecraft:profile", Map.of("properties", List.of(texProp)));
            diagPaths.put("minecraft:profile", skullKey);
        } else if (!skullSig.isEmpty() && sigKey != null) {
            diagnostics.error(m, sigKey, "'skull-signature' requires 'skull-texture'");
        }
    }

    private static Map<String, Object> parseEnchantments(YamlNode.Mapping enchMap, ConfigDiagnostics diagnostics) {
        if (enchMap.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        for (var entry : enchMap.entries().entrySet()) {
            String rawKey = entry.getKey();
            Key parsed = NativeItemComponents.normalizeComponentKey(rawKey);
            if (parsed == null) {
                diagnostics.error(enchMap, rawKey, "Invalid enchantment key '" + rawKey + "'");
                continue;
            }
            Integer level = ENCHANT_LEVEL.decode(entry.getValue(), diagnostics);
            out.put(parsed.asString(), level != null ? level : 1);
        }
        return out;
    }

    private static @Nullable Key parseOptionalKey(YamlNode.Mapping m, String keyName, ConfigDiagnostics diagnostics) {
        YamlNode node = m.childAdaptive(keyName);
        if (node == null) return null;
        String decoded = YamlCodec.STRING.decode(node, diagnostics);
        if (decoded == null) return null;
        String raw = decoded.strip();
        Key key = NativeItemComponents.normalizeComponentKey(raw);
        if (key == null) diagnostics.error(node.span(), node.path(), "Invalid namespaced key '" + raw + "'");
        return key;
    }

    private static @Nullable Integer parseOptionalHexRgb(YamlNode.Mapping m, String key, ConfigDiagnostics diagnostics) {
        YamlNode node = m.child(key);
        if (node == null) return null;
        String decoded = YamlCodec.STRING.decode(node, diagnostics);
        if (decoded == null) return null;
        String raw = decoded.strip();
        String hex = raw.startsWith("#") ? raw.substring(1) : raw;
        if (hex.length() != 6) {
            diagnostics.error(node.span(), node.path(), "Expected 6-digit hex color '#RRGGBB', got '" + raw + "'");
            return null;
        }
        try {
            return Integer.parseInt(hex, 16);
        } catch (NumberFormatException ex) {
            diagnostics.error(node.span(), node.path(), "Invalid hex color '" + raw + "'");
            return null;
        }
    }

    private static String readTrimmedString(YamlNode.Mapping m, String key, ConfigDiagnostics diagnostics) {
        String decoded = decodeChild(m, key, YamlCodec.STRING, diagnostics);
        return decoded != null ? decoded.strip() : "";
    }

    private static <T> @Nullable T decodeChild(
            YamlNode.Mapping m, String key, YamlCodec<T> codec, ConfigDiagnostics diagnostics
    ) {
        YamlNode node = m.child(key);
        return node != null ? codec.decode(node, diagnostics) : null;
    }
}
