package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlFieldReader;
import com.aether.core.config.YamlNode;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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

    static @Nullable Key normalizeComponentKey(String rawKey) {
        String trimmed = rawKey.strip().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) return null;
        int colon = trimmed.indexOf(':');
        String ns = colon > 0 ? trimmed.substring(0, colon) : "minecraft";
        String val = (colon > 0 ? trimmed.substring(colon + 1) : trimmed).replace('-', '_');
        if (!Key.parseableNamespace(ns) || !Key.parseableValue(val)) return null;
        return Key.key(ns, val);
    }

    static void lowerBasicShorthands(
            YamlFieldReader r, Map<String, Object> out, Map<String, String> diagPaths
    ) {
        String glintKey = r.rawKey("glint");
        Boolean glint = r.optNullable("glint", YamlCodec.BOOL);
        if (glint != null && glintKey != null) {
            out.put("minecraft:enchantment_glint_override", glint);
            diagPaths.put("minecraft:enchantment_glint_override", glintKey);
        }
        String cmdKey = r.rawKey("custom-model-data");
        YamlNode cmdNode = r.node("custom-model-data");
        if (cmdNode != null && cmdKey != null) {
            Object raw = cmdNode.rawValue();
            if (raw instanceof Number num) out.put("minecraft:custom_model_data", Map.of("floats", List.of(num)));
            else out.put("minecraft:custom_model_data", raw);
            diagPaths.put("minecraft:custom_model_data", cmdKey);
        }
        lowerCooldown(r, out, diagPaths);
    }

    static void lowerVisualAndEnchantShorthands(
            YamlFieldReader r, Map<String, Object> out, Map<String, String> diagPaths
    ) {
        String colorKey = r.rawKey("color");
        Integer rgb = parseOptionalHexRgb(r, "color");
        if (rgb != null && colorKey != null) {
            out.put("minecraft:dyed_color", rgb);
            diagPaths.put("minecraft:dyed_color", colorKey);
        }
        lowerSkull(r, out, diagPaths);
        String enchKey = r.rawKey("enchantments");
        YamlNode.Mapping enchMap = r.optMapping("enchantments");
        if (enchMap != null && enchKey != null) {
            Map<String, Object> enchants = parseEnchantments(enchMap, r.diagnostics());
            if (!enchants.isEmpty()) {
                out.put("minecraft:enchantments", enchants);
                diagPaths.put("minecraft:enchantments", enchKey);
            }
        }
    }

    static void applyHideTooltipSugar(
            @Nullable String hideKey, @Nullable Boolean hide,
            Map<String, Object> out, Map<String, String> diagPaths
    ) {
        if (hideKey == null || !Boolean.TRUE.equals(hide)) return;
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

    static List<String> parseRemoveComponents(YamlFieldReader r) {
        List<String> raw = r.optNullable("remove-components", YamlCodec.STRING_LIST);
        if (raw == null || raw.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(raw.size());
        for (int i = 0, n = raw.size(); i < n; i++) {
            String item = raw.get(i).strip();
            if (item.isEmpty()) continue;
            Key key = normalizeComponentKey(item);
            out.add(key != null ? key.asString() : item);
        }
        return List.copyOf(out);
    }

    private static void lowerCooldown(YamlFieldReader r, Map<String, Object> out, Map<String, String> diagPaths) {
        String cdKey = r.rawKey("cooldown");
        YamlNode.Mapping cd = r.optMapping("cooldown");
        if (cd == null || cdKey == null) return;
        cd.read(r.diagnostics(), cr -> {
            double sec = cr.opt("seconds", COOLDOWN_SECONDS, 0.05D);
            Key group = parseOptionalKey(cr, "group");
            Map<String, Object> map = new LinkedHashMap<>(2);
            map.put("seconds", sec);
            if (group != null) map.put("cooldown_group", group.asString());
            out.put("minecraft:use_cooldown", map);
            diagPaths.put("minecraft:use_cooldown", cdKey);
            return null;
        });
    }

    private static void lowerSkull(YamlFieldReader r, Map<String, Object> out, Map<String, String> diagPaths) {
        String skullKey = r.rawKey("skull-texture");
        String sigKey = r.rawKey("skull-signature");
        String skull = r.opt("skull-texture", YamlCodec.STRING, "").strip();
        String skullSig = r.opt("skull-signature", YamlCodec.STRING, "").strip();
        if (!skull.isEmpty() && skullKey != null) {
            Map<String, Object> texProp = skullSig.isEmpty()
                    ? Map.of("name", "textures", "value", skull)
                    : Map.of("name", "textures", "value", skull, "signature", skullSig);
            out.put("minecraft:profile", Map.of("properties", List.of(texProp)));
            diagPaths.put("minecraft:profile", skullKey);
        } else if (!skullSig.isEmpty() && sigKey != null) {
            r.diagnostics().error(r.mapping(), sigKey, "'skull-signature' requires 'skull-texture'");
        }
    }

    private static Map<String, Object> parseEnchantments(YamlNode.Mapping enchMap, ConfigDiagnostics diagnostics) {
        if (enchMap.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        for (var entry : enchMap.entries().entrySet()) {
            String rawKey = entry.getKey();
            Key parsed = normalizeComponentKey(rawKey);
            if (parsed == null) {
                diagnostics.error(enchMap, rawKey, "Invalid enchantment key '" + rawKey + "'");
                continue;
            }
            Integer level = ENCHANT_LEVEL.decode(entry.getValue(), diagnostics);
            out.put(parsed.asString(), level != null ? level : 1);
        }
        return out;
    }

    private static @Nullable Key parseOptionalKey(YamlFieldReader r, String keyName) {
        YamlNode node = r.node(keyName);
        if (node == null) return null;
        ConfigDiagnostics diagnostics = r.diagnostics();
        String decoded = YamlCodec.STRING.decode(node, diagnostics);
        if (decoded == null) return null;
        String raw = decoded.strip();
        Key key = normalizeComponentKey(raw);
        if (key == null) diagnostics.error(node.span(), node.path(), "Invalid namespaced key '" + raw + "'");
        return key;
    }

    private static @Nullable Integer parseOptionalHexRgb(YamlFieldReader r, String key) {
        YamlNode node = r.node(key);
        if (node == null) return null;
        ConfigDiagnostics diagnostics = r.diagnostics();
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
}
