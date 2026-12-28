package com.aether.sky.addon.biomes;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.block.Biome;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Immutable registry metadata shared by tab completion, categories and paged selection. */
record BiomeMeta(NamespacedKey key, String keyStr, String value, Material icon) {
    static final List<String> CATEGORIES = List.of("all", "forest", "desert", "snow", "ocean", "nether", "end");
    private static final Map<String, List<String>> CATEGORY_KEYWORDS = Map.of(
            "forest", List.of("forest", "taiga", "jungle", "grove", "cherry", "woods", "birch"),
            "desert", List.of("desert", "badlands", "savanna", "mesa"),
            "snow", List.of("snow", "ice", "frozen", "glacier", "peaks"),
            "ocean", List.of("ocean", "river", "beach", "swamp", "mangrove"),
            "nether", List.of("nether", "crimson", "warped", "soul_sand", "basalt"),
            "end", List.of("end")
    );
    private record IconRule(Material material, List<String> keywords) {}
    private static final List<IconRule> BIOME_ICONS = List.of(
            new IconRule(Material.SAND, CATEGORY_KEYWORDS.get("desert")),
            new IconRule(Material.SNOW_BLOCK, CATEGORY_KEYWORDS.get("snow")),
            new IconRule(Material.CHERRY_SAPLING, List.of("cherry")),
            new IconRule(Material.WATER_BUCKET, CATEGORY_KEYWORDS.get("ocean")),
            new IconRule(Material.NETHERRACK, CATEGORY_KEYWORDS.get("nether")),
            new IconRule(Material.END_STONE, CATEGORY_KEYWORDS.get("end"))
    );

    static List<BiomeMeta> catalog(Registry<Biome> registry) {
        List<BiomeMeta> built = new ArrayList<>();
        for (var biome : registry) {
            var key = registry.getKeyOrThrow(biome);
            String value = key.value();
            built.add(new BiomeMeta(key, key.toString(), value, icon(value)));
        }
        return List.copyOf(built);
    }

    boolean matchesCategory(String filter) {
        if (filter.isEmpty()) return true;
        List<String> keywords = CATEGORY_KEYWORDS.get(filter);
        if (keywords == null) return value.contains(filter);
        for (String kw : keywords) {
            if (value.contains(kw)) return true;
        }
        return false;
    }

    static Material icon(String name) {
        for (IconRule rule : BIOME_ICONS) {
            for (String kw : rule.keywords) {
                if (name.contains(kw)) return rule.material;
            }
        }
        return Material.GRASS_BLOCK;
    }
}
