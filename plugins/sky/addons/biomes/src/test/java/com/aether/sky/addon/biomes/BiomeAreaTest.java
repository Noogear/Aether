package com.aether.sky.addon.biomes;

import com.aether.core.config.YamlLoader;
import com.aether.core.config.YamlSection;
import com.aether.gameplay.cooldown.CooldownStore;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import net.kyori.adventure.text.TranslatableComponent;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BiomeAreaTest {
    @Test
    void categoryFiltersPreserveIconPriorityAndCustomBiomeMatching() {
        var key = new NamespacedKey("custom", "frozen_river");
        var biome = new BiomeMeta(key, key.toString(), key.value(), BiomeMeta.icon(key.value()));
        assertTrue(biome.matchesCategory("snow"));
        assertTrue(biome.matchesCategory("ocean"));
        assertTrue(biome.matchesCategory("river"));
        assertFalse(biome.matchesCategory("forest"));
        assertEquals(Material.SNOW_BLOCK, biome.icon());
        assertEquals(Material.CHERRY_SAPLING, BiomeMeta.icon("cherry_grove"));
        assertEquals(Material.GRASS_BLOCK, BiomeMeta.icon("forest"));
    }

    @Test
    void explicitDimensionFiltersReplaceOnlyTheSpecifiedDimension() {
        var defaults = BiomePolicy.CODEC.decodeOrThrow(YamlLoader.loadResource(getClass(), "/config.yml"));
        var partial = BiomePolicy.CODEC.decodeOrThrow(YamlLoader.parseString("dimensions: {nether: []}"));
        assertEquals(defaults.filters(), BiomePolicy.CODEC.decodeOrThrow(YamlSection.EMPTY).filters());
        assertTrue(defaults.filters().containsValue(World.Environment.NETHER));
        assertFalse(partial.filters().containsValue(World.Environment.NETHER));
        assertTrue(partial.filters().containsValue(World.Environment.THE_END));
    }

    @Test void negativeChunksAndReversedSelection() {
        var area = new Island.Area(0, 0, 32, 3, 25, 80);
        assertEquals(9, BiomeArea.select(area, "id island".split(" "), 0, 0).chunkCount());
        var selection = BiomeArea.select(area, "id area 0 4 -1 -1".split(" "), 0, 0);
        assertEquals(new BiomeArea(-4, -4, 3, 7), selection);
        assertEquals(4, selection.chunkCount());
        var clipped = BiomeArea.select(area, "id area 0 0 32 8".split(" "), 0, 0);
        assertEquals(area.maxX(), clipped.endX());
        assertEquals(2, clipped.chunkCount());
        assertEquals(9, BiomeArea.rectangle(Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE)
                .clip(area).chunkCount());
        assertThrows(IllegalStateException.class, () -> BiomeArea.select(area, "id area 32 0 48 8".split(" "), 0, 0));
        assertThrows(IllegalStateException.class, () -> BiomeArea.select(area, "id chunk 1".split(" "), 0, 0));
        assertThrows(IllegalStateException.class, () -> BiomeArea.select(area, "id area 1 2".split(" "), 0, 0));
        assertThrows(IllegalStateException.class, () -> new BiomeArea(-5000, -5000, 5000, 5000).chunkCount());
    }
    @Test
    void biomeLabelsKeepCustomRegistryIdsAsFallbacks() {
        var key = new NamespacedKey("example", "custom/grove");
        var name = (TranslatableComponent) BiomesPlugin.biomeName(key);
        assertEquals("biome.example.custom.grove", name.key());
        assertEquals("example:custom/grove", name.fallback());
    }

    @Test void cooldownIsPerIslandAndFailedChargesAndEditsReleaseIt() {
        try (var store = new CooldownStore(8)) {
            var timer = store.timer("sky:biome");
            UUID id = UUID.randomUUID();
            var rejected = BiomeChanges.timed(timer, id, 60, () -> { throw new IllegalStateException(); });
            assertTrue(rejected.isCompletedExceptionally());
            assertEquals(0, timer.remainingNanos(id));
            var failed = BiomeChanges.timed(timer, id, 60, () -> CompletableFuture.failedFuture(new IllegalStateException()));
            assertTrue(failed.isCompletedExceptionally());
            assertEquals(0, timer.remainingNanos(id));
            BiomeChanges.timed(timer, id, 60, () -> CompletableFuture.completedFuture(null)).join();
            assertThrows(IllegalStateException.class, () ->
                    BiomeChanges.timed(timer, id, 60, () -> { throw new AssertionError(); }));
            BiomeChanges.timed(timer, id, 0, () -> CompletableFuture.completedFuture(null)).join();
            assertTrue(timer.remainingNanos(id) > 0);
            BiomeChanges.timed(timer, UUID.randomUUID(), 60, () -> CompletableFuture.completedFuture(null)).join();
        }
    }

    @Test void feedbackAcceptsSimpleParticlesAndRejectsOnesRequiringBlockData() {
        BiomeChanges.Style.of(60, "minecraft:block.amethyst_block.chime", "HAPPY_VILLAGER");
        BiomeChanges.Style.of(0, "", "");
        assertThrows(IllegalArgumentException.class, () -> BiomeChanges.Style.of(0, "", "BLOCK"));
    }

    @Test void defaultPolicyMatchesVanillaDimensionsAndAllowsDataPacks() {
        var cfg = BiomePolicy.CODEC.decodeOrThrow(YamlLoader.loadStream(getClass().getResourceAsStream("/config.yml")));
        assertEquals(100L, cfg.priceFor("minecraft:plains"));
        assertEquals(60, cfg.style().seconds());
        assertTrue(cfg.matches(NamespacedKey.minecraft("plains"), World.Environment.NORMAL));
        assertFalse(cfg.matches(NamespacedKey.minecraft("the_void"), World.Environment.NORMAL));
        assertTrue(cfg.matches(NamespacedKey.minecraft("nether_wastes"), World.Environment.NETHER));
        assertFalse(cfg.matches(NamespacedKey.minecraft("nether_wastes"), World.Environment.NORMAL));
        assertTrue(cfg.matches(NamespacedKey.minecraft("the_end"), World.Environment.THE_END));
        assertFalse(cfg.matches(NamespacedKey.minecraft("the_end"), World.Environment.NORMAL));
        assertTrue(cfg.matches(new NamespacedKey("example", "salt_flats"), World.Environment.THE_END));
    }

    @Test void aliasesHaveOnePricePermissionAndDimensionAndRejectAmbiguousOverrides() {
        var cfg = BiomePolicy.CODEC.decodeOrThrow(YamlLoader.parseString("""
                cost-per-chunk: 11
                blacklist: [desert]
                prices: {plains: 19}
                permissions: {plains: '  sky.biome  '}
                """));
        assertFalse(cfg.matches(NamespacedKey.minecraft("desert"), World.Environment.NORMAL));
        assertEquals(19L, cfg.priceFor("minecraft:plains"));
        assertEquals("sky.biome", cfg.permissions().get("minecraft:plains"));
        assertEquals(11L, cfg.priceFor("example:unknown"));
        for (String bad : List.of("dimensions:\n  nether: [plains]\n  normal: [minecraft:plains]",
                "prices:\n  plains: 1\n  minecraft:plains: 2", "blacklist: [UpperCase]")) {
            assertThrows(IllegalArgumentException.class, () -> BiomePolicy.CODEC.decodeOrThrow(YamlLoader.parseString(bad)));
        }
    }

    @Test void adminCompletionPreservesLeadingArgumentsForGreedyCommands() {
        var admin = new BiomeAdmin(null, null, null, null);
        var names = List.of("minecraft:plains", "example:salt_flats");
        assertEquals(List.of("set Alex minecraft:plains", "set Alex example:salt_flats"),
                admin.suggest(null, "set Alex m", names));
        assertEquals(List.of("chunk minecraft:plains", "chunk example:salt_flats"),
                admin.suggest(null, "chunk ", names));
        assertTrue(admin.suggest(null, "reload ", names).isEmpty());
    }

    @Test void chargesOnlyTheFrozenGeneratedChunksAndRejectsAnEmptyPlanEvenWhenFree() {
        var bounds = new Island.Area(0, 0, 32, 3, 25, 80);
        assertEquals(9, BiomeArea.island(bounds).chunkCount());
        assertEquals(300L, BiomeChanges.cost(100L, 3));
        assertEquals(0L, BiomeChanges.cost(0L, 3));
        assertEquals("addons.biome-unexplored", assertThrows(SkyProblem.class, () -> BiomeChanges.cost(0L, 0)).key());
        assertThrows(SkyProblem.class, () -> BiomeChanges.cost(1, BiomeArea.MAX_CHUNKS + 1));
    }
}
