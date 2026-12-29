package com.aether.engine.item;

import com.aether.core.config.YamlCodec;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import org.bukkit.Material;
import org.jspecify.annotations.Nullable;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Headless-safe {@link Material} classification and token matching helpers shared across engine,
 * gameplay, and plugin modules without invoking {@code Material#isAir()}.
 */
@ThreadSafe
public final class Materials {

    private Materials() {}

    /** Returns {@code true} when {@code material} is {@code null} or any vanilla air variant. */
    public static boolean isAir(@Nullable Material material) {
        return material == null
                || material == Material.AIR
                || material == Material.CAVE_AIR
                || material == Material.VOID_AIR;
    }

    /**
     * Matches a vanilla material token (optional {@code minecraft:} prefix; {@code -} and space
     * separators tolerated), rejecting foreign namespaces and legacy materials.
     */
    public static @Nullable Material match(@Nullable String raw) {
        String id = stripMinecraftNamespace(raw);
        if (id == null) return null;
        Material direct = Material.getMaterial(normalizeEnumName(id));
        if (direct != null && !direct.isLegacy()) return direct;
        Material matched = Material.matchMaterial(id);
        return (matched != null && !matched.isLegacy()) ? matched : null;
    }

    /**
     * Matches a vanilla material token like {@link #match(String)}, additionally accepting
     * punctuation-insensitive aliases such as {@code "grassblock"} via a lazy lookup map.
     */
    public static @Nullable Material matchNormalized(@Nullable String raw) {
        Material direct = match(raw);
        if (direct != null) return direct;
        String id = stripMinecraftNamespace(raw);
        return id != null ? NormalizedHolder.BY_KEY.get(YamlCodec.normalizeKey(id)) : null;
    }

    private static @Nullable String stripMinecraftNamespace(@Nullable String raw) {
        if (raw == null) return null;
        String id = raw.strip();
        if (id.isEmpty()) return null;
        if (id.regionMatches(true, 0, "minecraft:", 0, 10)) {
            id = id.substring(10).strip();
            if (id.isEmpty()) return null;
        }
        return id.indexOf(':') >= 0 ? null : id;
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

    private static final class NormalizedHolder {
        static final Map<String, Material> BY_KEY = buildNormalized();

        private static Map<String, Material> buildNormalized() {
            EnumSet<Material> all = EnumSet.allOf(Material.class);
            Map<String, Material> map = new HashMap<>(all.size() * 2);
            for (Material mat : all) {
                if (!mat.isLegacy()) {
                    map.putIfAbsent(YamlCodec.normalizeKey(mat.name()), mat);
                }
            }
            return Map.copyOf(map);
        }
    }
}
