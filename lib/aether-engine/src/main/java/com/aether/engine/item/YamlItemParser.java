package com.aether.engine.item;

import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlSection;
import net.kyori.adventure.key.Key;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.inventory.ItemRarity;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Line-aware YAML parser compiling a {@link YamlSection} into an immutable {@link ItemSpec}
 * with {@link ConfigDiagnostics} path/line error collection and zero reflection.
 */
public final class YamlItemParser {

    private YamlItemParser() {}

    /** Parses an {@link ItemSpec}, throwing {@link ConfigDiagnostics.ValidationException} on any error. */
    public static ItemSpec parse(YamlSection section) {
        ConfigDiagnostics diagnostics = new ConfigDiagnostics();
        ItemSpec spec = parse(section, diagnostics);
        diagnostics.throwIfErrors(section.sourceName());
        return Objects.requireNonNull(spec);
    }

    /** Parses an {@link ItemSpec} collecting all validation errors into {@code diagnostics}. */
    public static @Nullable ItemSpec parse(YamlSection section, ConfigDiagnostics diagnostics) {
        Objects.requireNonNull(section, "section");
        Objects.requireNonNull(diagnostics, "diagnostics");
        Material mat = parseMaterial(section, diagnostics);
        String ceRaw = section.string("craftengine", "").strip();
        int amount = diagnostics.requireIntInRange(section, "amount", 1, 99, 1);
        ItemSpec.TextPart text = parseText(section);
        ItemSpec.VisualPart visual = parseVisual(section, diagnostics);
        ItemSpec.MechanicsPart mechanics = parseMechanics(section, diagnostics);
        if (mat == null || diagnostics.hasErrors()) return null;
        return new ItemSpec(mat, ceRaw.isEmpty() ? null : ceRaw, amount, text, visual, mechanics);
    }

    private static @Nullable Material parseMaterial(YamlSection s, ConfigDiagnostics diagnostics) {
        String raw = s.string("material", "").strip();
        if (raw.isEmpty()) {
            if (!s.string("craftengine", "").isBlank()) return Material.PAPER;
            diagnostics.error(s, "material", "Item requires 'material' or 'craftengine'");
            return null;
        }
        Material mat = Material.matchMaterial(raw.toUpperCase(Locale.ROOT));
        if (mat == null || mat == Material.AIR) {
            diagnostics.error(s, "material", "Unknown or non-item material '" + raw + "'");
            return null;
        }
        return mat;
    }

    private static ItemSpec.TextPart parseText(YamlSection s) {
        String nameRaw = s.contains("name") ? s.string("name", "") : null;
        String itemNameRaw = s.contains("item-name") ? s.string("item-name", "") : null;
        List<String> loreRaw = s.stringList("lore");
        return ItemSpec.TextPart.compile(nameRaw, itemNameRaw, loreRaw);
    }

    private static ItemSpec.VisualPart parseVisual(YamlSection s, ConfigDiagnostics diagnostics) {
        Key itemModel = parseOptionalKey(s, "item-model", diagnostics);
        Key tooltipStyle = parseOptionalKey(s, "tooltip-style", diagnostics);
        boolean hideTooltip = s.boolValue("hide-tooltip", false);
        Boolean glint = s.contains("glint") ? s.boolValue("glint", false) : null;
        ItemRarity rarity = s.contains("rarity")
                ? diagnostics.requireEnum(s, "rarity", ItemRarity.class, ItemRarity.COMMON)
                : null;
        Color color = parseOptionalColor(s, "color", diagnostics);
        ItemSpec.CustomModelSpec cmd = parseCustomModelData(s, diagnostics);
        String skull = s.string("skull-texture", "").strip();
        return new ItemSpec.VisualPart(
                itemModel, tooltipStyle, hideTooltip, glint, rarity, color,
                cmd, skull.isEmpty() ? null : skull
        );
    }

    private static ItemSpec.MechanicsPart parseMechanics(YamlSection s, ConfigDiagnostics diagnostics) {
        Integer maxStack = s.contains("max-stack-size")
                ? diagnostics.requireIntInRange(s, "max-stack-size", 1, 99, 64) : null;
        Integer damage = s.contains("damage")
                ? diagnostics.requireIntInRange(s, "damage", 0, 1_000_000, 0) : null;
        Integer maxDamage = s.contains("max-damage")
                ? diagnostics.requireIntInRange(s, "max-damage", 1, 1_000_000, 1) : null;
        boolean unbreakable = s.boolValue("unbreakable", false);
        Map<Key, Integer> enchants = parseEnchantments(s.section("enchantments"), diagnostics);
        float cooldownSec = 0.0F;
        Key cooldownGroup = null;
        if (s.contains("cooldown")) {
            YamlSection cd = s.section("cooldown");
            double sec = diagnostics.requireDoubleInRange(cd, "seconds", 0.05D, 86_400.0D, 0.05D);
            cooldownSec = (float) sec;
            cooldownGroup = parseOptionalKey(cd, "group", diagnostics);
        }
        return new ItemSpec.MechanicsPart(maxStack, damage, maxDamage, unbreakable, enchants, cooldownSec, cooldownGroup);
    }

    private static ItemSpec.@Nullable CustomModelSpec parseCustomModelData(YamlSection s, ConfigDiagnostics diagnostics) {
        if (!s.contains("custom-model-data")) return null;
        YamlSection cmd = s.section("custom-model-data");
        if (cmd.isEmpty()) {
            double single = diagnostics.requireDoubleInRange(s, "custom-model-data", -1e9D, 1e9D, 0.0D);
            return new ItemSpec.CustomModelSpec(new float[]{(float) single}, new boolean[0], List.of());
        }
        float[] floats = parseFloatArray(cmd, "floats", diagnostics);
        boolean[] flags = parseBoolArray(cmd, "flags");
        List<String> strings = cmd.stringList("strings");
        return new ItemSpec.CustomModelSpec(floats, flags, strings);
    }

    private static Map<Key, Integer> parseEnchantments(YamlSection enchSec, ConfigDiagnostics diagnostics) {
        if (enchSec.isEmpty()) return Map.of();
        Map<Key, Integer> out = new LinkedHashMap<>();
        for (String rawKey : enchSec.keys()) {
            Key parsed = parseKeyString(rawKey);
            if (parsed == null) {
                diagnostics.error(enchSec, rawKey, "Invalid enchantment key '" + rawKey + "'");
                continue;
            }
            int level = diagnostics.requireIntInRange(enchSec, rawKey, 1, 255, 1);
            out.put(parsed, level);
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
        if (!Key.parseableNamespace(ns) || !Key.parseableValue(val)) return null;
        return Key.key(ns, val);
    }

    private static @Nullable Color parseOptionalColor(YamlSection s, String path, ConfigDiagnostics diagnostics) {
        if (!s.contains(path)) return null;
        String raw = s.string(path, "").strip();
        String hex = raw.startsWith("#") ? raw.substring(1) : raw;
        if (hex.length() != 6) {
            diagnostics.error(s, path, "Expected 6-digit hex color '#RRGGBB', got '" + raw + "'");
            return null;
        }
        try {
            return Color.fromRGB(Integer.parseInt(hex, 16));
        } catch (NumberFormatException ex) {
            diagnostics.error(s, path, "Invalid hex color '" + raw + "'");
            return null;
        }
    }

    private static float[] parseFloatArray(YamlSection s, String path, ConfigDiagnostics diagnostics) {
        List<String> raw = s.stringList(path);
        if (raw.isEmpty()) return new float[0];
        float[] out = new float[raw.size()];
        int count = 0;
        for (String item : raw) {
            try {
                float f = Float.parseFloat(item.trim());
                if (!Float.isFinite(f)) throw new NumberFormatException("Non-finite");
                out[count++] = f;
            } catch (NumberFormatException ex) {
                diagnostics.error(s, path, "Invalid float '" + item + "' in custom-model-data.floats");
            }
        }
        return count == out.length ? out : java.util.Arrays.copyOf(out, count);
    }

    private static boolean[] parseBoolArray(YamlSection s, String path) {
        List<String> raw = s.stringList(path);
        if (raw.isEmpty()) return new boolean[0];
        boolean[] out = new boolean[raw.size()];
        for (int i = 0; i < raw.size(); i++) out[i] = Boolean.parseBoolean(raw.get(i).trim());
        return out;
    }
}
