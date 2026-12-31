package com.aether.sky.addon.biomes;

import com.aether.core.config.YamlCodec;
import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** One immutable, canonical policy for menus, completions, administrator operations and paid edits. */
record BiomePolicy(Set<String> blacklist, Object2LongMap<String> prices, Map<String, String> permissions,
                   Map<String, World.Environment> filters, BiomeChanges.Style style) {
    private record DimFilters(List<String> nether, List<String> end, List<String> normal) {}

    private static YamlCodec<DimFilters> dimensionCodec() {
        var defaults = YamlLoader.loadResource(BiomePolicy.class, "/config.yml").section("dimensions");
        return YamlCodec.record(
                YamlCodec.STRING_LIST.optionalFrom("nether", defaults),
                YamlCodec.STRING_LIST.optionalFrom("end", defaults),
                YamlCodec.STRING_LIST.optionalFrom("normal", defaults),
                DimFilters::new);
    }

    private static final YamlCodec<DimFilters> DIM_CODEC = dimensionCodec();
    static final YamlCodec<BiomePolicy> CODEC = YamlCodec.record(
            YamlCodec.longRange(0L, 1_000_000_000_000L).optional("cost-per-chunk", 100L),
            YamlCodec.STRING_LIST.optional("blacklist", List.of("minecraft:the_void")),
            YamlCodec.mapOf(YamlCodec.longRange(0L, 1_000_000_000_000L)).optional("prices", Map.of()),
            YamlCodec.mapOf(YamlCodec.STRING).optional("permissions", Map.of()),
            DIM_CODEC.optional("dimensions", DIM_CODEC.decodeOrThrow(YamlSection.EMPTY)),
            YamlCodec.intRange(0, 86400).optional("cooldown-seconds", 60),
            YamlCodec.STRING.optional("change-sound", "minecraft:block.amethyst_block.chime"),
            YamlCodec.STRING.optional("change-particle", "HAPPY_VILLAGER"),
            (rate, blacklist, pricesMap, perms, dims, seconds, sound, particle) -> {
                Object2LongOpenHashMap<String> prices = new Object2LongOpenHashMap<>(pricesMap.size());
                prices.defaultReturnValue(rate);
                for (var entry : pricesMap.entrySet()) {
                    String key = canonical(entry.getKey());
                    if (prices.containsKey(key)) throw new IllegalArgumentException("Duplicate biome price " + key);
                    prices.put(key, entry.getValue().longValue());
                }
                Map<String, World.Environment> filters = new HashMap<>();
                dims.nether.forEach(k -> unique(filters, k, World.Environment.NETHER));
                dims.end.forEach(k -> unique(filters, k, World.Environment.THE_END));
                dims.normal.forEach(k -> unique(filters, k, World.Environment.NORMAL));
                Map<String, String> permissions = new HashMap<>();
                perms.forEach((k, v) -> unique(permissions, k, v.strip()));
                var denied = blacklist.stream().map(BiomePolicy::canonical).collect(Collectors.toUnmodifiableSet());
                return new BiomePolicy(denied, Object2LongMaps.unmodifiable(prices),
                        Map.copyOf(permissions), Map.copyOf(filters), BiomeChanges.Style.of(seconds, sound, particle));
            });

    private static String canonical(String raw) {
        var key = NamespacedKey.fromString(raw.strip());
        if (key == null) throw new IllegalArgumentException("Invalid biome key " + raw);
        return key.toString();
    }

    private static <T> void unique(Map<String, T> destination, String raw, T value) {
        var key = canonical(raw);
        if (destination.putIfAbsent(key, value) != null) throw new IllegalArgumentException("Duplicate biome setting " + key);
    }

    boolean matches(NamespacedKey key, World.Environment env) {
        return matches(key, key.toString(), env);
    }

    boolean matches(NamespacedKey key, String id, World.Environment env) {
        if (blacklist.contains(id)) return false;
        var fallback = "minecraft".equals(key.getNamespace()) ? World.Environment.NORMAL : env;
        return filters.getOrDefault(id, fallback) == env;
    }

    long priceFor(String key) { return prices.getLong(key); }
}
