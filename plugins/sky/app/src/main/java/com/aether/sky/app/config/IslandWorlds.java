package com.aether.sky.app.config;

import com.aether.core.config.YamlCodec;
import com.aether.sky.api.Island;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameRule;
import org.bukkit.NamespacedKey;
import org.bukkit.World;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;

/** Immutable startup policy for the shared grid and managed dimensions. */
public record IslandWorlds(Difficulty difficulty, Map<NamespacedKey, Object> gameRules, boolean overrideSpacing,
                           boolean lazy, LongPredicate reserved, Spawn spawn, Outside outside) {
    /** Coordinates are inclusive block positions in a configured dimension. */
    public record Spawn(boolean enabled, String world, int minX, int minZ, int maxX, int maxZ) {
        static final Spawn NONE = new Spawn(false, "*", -32, -32, 31, 31);
        public Spawn {
            if (minX > maxX || minZ > maxZ) throw new IllegalArgumentException("Reversed spawn region");
        }
        public boolean contains(String key, int x, int z) {
            return enabled && (world.equals("*") || world.equals(key)) && x >= minX && x <= maxX && z >= minZ && z <= maxZ;
        }
        public boolean overlaps(Island.Area area) {
            return enabled && minX <= area.maxX() && maxX >= area.minX() && minZ <= area.maxZ() && maxZ >= area.minZ();
        }
    }
    /** Only explicitly enabled off-island actions are permitted. */
    public record Outside(boolean interact, boolean restrict, boolean requireBypassToggle, Set<Key> defaults) {
        static final Outside DEFAULT = new Outside(false, true, true, Set.of());
    }

    private record Reserved(LongSet indexes) implements LongPredicate {
        @Override public boolean test(long index) { return indexes.contains(index); }
    }

    static final IslandWorlds DEFAULT = new IslandWorlds(Difficulty.NORMAL, Map.of(), false, true,
            new Reserved(LongSets.EMPTY_SET), Spawn.NONE, Outside.DEFAULT);
    private static final YamlCodec<Spawn> SPAWN = YamlCodec.record(
            YamlCodec.BOOL.optional("enabled", false), YamlCodec.NON_BLANK_STRING.optional("world", "*"),
            YamlCodec.INT.optional("min-x", -32), YamlCodec.INT.optional("min-z", -32),
            YamlCodec.INT.optional("max-x", 31), YamlCodec.INT.optional("max-z", 31), Spawn::new);
    private static final YamlCodec<Set<Key>> SETTINGS = YamlCodec.mapOf(YamlCodec.BOOL).flatMap((map, node, diag) -> {
        var rules = EnumSet.noneOf(Key.class);
        map.forEach((name, value) -> {
            var flag = Key.forFlag(name.toLowerCase(Locale.ROOT).replace('-', '_'));
            if (flag == null) diag.error(node.span(), node.path(), "Unknown off-island setting " + name);
            else if (value) rules.add(flag);
        });
        return Set.copyOf(rules);
    });

    private static final YamlCodec<Map<NamespacedKey, Object>> GAME_RULES =
            YamlCodec.mapOf(YamlCodec.NON_BLANK_STRING).flatMap((map, node, diag) -> {
                var result = new LinkedHashMap<NamespacedKey, Object>();
                map.forEach((name, raw) -> {
                    var id = NamespacedKey.fromString(name.strip());
                    Object value = parseValue(raw.strip());
                    if (id == null || value == null || !validRule(id, value)) {
                        diag.error(node.span(), node.path(), "Invalid game rule " + name + "=" + raw);
                    } else if (result.putIfAbsent(id, value) != null) {
                        diag.error(node.span(), node.path(), "Duplicate game rule " + id);
                    }
                });
                return Map.copyOf(result);
            });

    private static @org.jspecify.annotations.Nullable Object parseValue(String value) {
        if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) return Boolean.valueOf(value);
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static boolean validRule(NamespacedKey id, Object value) {
        if (Bukkit.getServer() == null) return true;
        var rule = RegistryAccess.registryAccess().getRegistry(RegistryKey.GAME_RULE).get(id);
        return rule != null && rule.getType().isInstance(value);
    }

    static final YamlCodec<IslandWorlds> CODEC = YamlCodec.mapping("Expected island world settings", r -> {
        var rules = r.opt("world-default-settings", SETTINGS, Set.<Key>of());
        var slots = new LongOpenHashSet();
        for (long id : r.opt("reserved-grid-slots", YamlCodec.listOf(YamlCodec.longRange(0, 16_000_000_000_000L)), List.<Long>of())) slots.add(id);
        return new IslandWorlds(r.opt("default-world-difficulty", YamlCodec.enumOf(Difficulty.class), Difficulty.NORMAL),
                r.opt("default-world-game-rules", GAME_RULES, Map.of()),
                r.opt("override-spacing-safety-check", YamlCodec.BOOL, false),
                r.opt("lazy-paste-extra-dimensions", YamlCodec.BOOL, true), new Reserved(LongSets.unmodifiable(slots)),
                r.opt("spawn-region", SPAWN, Spawn.NONE), new Outside(
                        r.opt("allow-off-island-interact", YamlCodec.BOOL, false),
                        r.opt("restrict-player-movement", YamlCodec.BOOL, true),
                        r.opt("require-bypass-toggle", YamlCodec.BOOL, true), rules));
    });

    public void apply(World world) {
        world.setDifficulty(difficulty);
        if (gameRules.isEmpty()) return;
        var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.GAME_RULE);
        gameRules.forEach((key, value) -> {
            var rule = registry.get(key);
            if (rule == null || !apply(world, rule, value)) throw new IllegalStateException("Cannot apply game rule " + key);
        });
    }

    private static <T> boolean apply(World world, GameRule<T> rule, Object value) {
        return world.setGameRule(rule, rule.getType().cast(value));
    }
}
