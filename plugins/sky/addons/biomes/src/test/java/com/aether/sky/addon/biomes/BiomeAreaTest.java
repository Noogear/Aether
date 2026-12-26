package com.aether.sky.addon.biomes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import net.kyori.adventure.text.TranslatableComponent;
import org.bukkit.NamespacedKey;
import com.aether.sky.api.Island;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BiomeAreaTest {
    @Test void negativeChunksAndReversedSelection() {
        var area = new Island.Area(0, 0, 32, 3, 25, 80);
        assertEquals(9, BiomeArea.select(area, "id island".split(" "), 0, 0).chunks().length);
        var selection = BiomeArea.select(area, "id area 0 4 -1 -1".split(" "), 0, 0);
        assertEquals(new BiomeArea(-4, -4, 3, 7), selection);
        assertEquals(4, selection.chunks().length);
        assertThrows(IllegalStateException.class, () -> BiomeArea.select(area, "id area 0 0 32 8".split(" "), 0, 0));
    }
    @Test
    void biomeLabelsKeepCustomRegistryIdsAsFallbacks() {
        var key = new NamespacedKey("example", "custom/grove");
        var name = (TranslatableComponent) BiomesPlugin.biomeName(key);
        assertEquals("biome.example.custom.grove", name.key());
        assertEquals("example:custom/grove", name.fallback());
    }
}
