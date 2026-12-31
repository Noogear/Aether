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
    private enum Category {
        ALL(Material.GRASS_BLOCK),
        FOREST(Material.CHERRY_SAPLING, "taiga", "jungle", "grove", "cherry", "woods", "birch"),
        DESERT(Material.SAND, "badlands", "savanna", "mesa"),
        SNOW(Material.SNOW_BLOCK, "ice", "frozen", "glacier", "peaks"),
        OCEAN(Material.WATER_BUCKET, "river", "beach", "swamp", "mangrove"),
        NETHER(Material.NETHERRACK, "crimson", "warped", "soul_sand", "basalt"),
        END(Material.END_STONE);

        final String id = name().toLowerCase(java.util.Locale.ROOT);
        final Material icon;
        final String[] keywords;

        Category(Material icon, String... keywords) {
            this.icon = icon;
            this.keywords = keywords;
        }

        boolean matches(String value) {
            if (this == ALL || value.contains(id)) return true;
            for (String key : keywords) if (value.contains(key)) return true;
            return false;
        }
    }

    private static final Map<String, Category> INDEX = java.util.Arrays.stream(Category.values())
            .collect(java.util.stream.Collectors.toUnmodifiableMap(c -> c.id, c -> c));
    static final List<String> CATEGORIES = java.util.Arrays.stream(Category.values()).map(c -> c.id).toList();
    // Icon precedence differs from menu order. Only cherry groves use a sapling.
    private static final List<Category> ICON_ORDER = List.of(Category.DESERT, Category.SNOW, Category.FOREST,
            Category.OCEAN, Category.NETHER, Category.END);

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
        var category = INDEX.get(filter);
        return category == null ? value.contains(filter) : category.matches(value);
    }

    static Material icon(String name) {
        for (var rule : ICON_ORDER) {
            if (rule == Category.FOREST ? name.contains("cherry") : rule.matches(name)) return rule.icon;
        }
        return Category.ALL.icon;
    }
}
