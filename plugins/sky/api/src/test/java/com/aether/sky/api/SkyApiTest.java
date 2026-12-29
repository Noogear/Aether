package com.aether.sky.api;

import com.aether.core.config.YamlLoader;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.quest.IslandQuestBridge;
import com.aether.sky.api.GameModeProfile.Placement;
import com.aether.sky.api.GameModeProfile.Spawn;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SkyApiTest {
    @Test
    void islandIdentityIgnoresVersionAndAreaExposesBounds() {
        UUID id = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        var area = new Island.Area(1, -1, 32, 4, 16, 80);
        var a = new Island(id, owner, "One", area, "classic", 1L);
        var b = new Island(id, owner, "Two", area.resize(6), "classic", 9L);
        assertTrue(a.sameIsland(b));
        assertFalse(a.sameIsland(null));
        assertEquals(30, area.minChunkX());
        assertEquals(33, area.maxChunkX());
        assertEquals(-34, area.minChunkZ());
        assertEquals(-31, area.maxChunkZ());
        assertThrows(IllegalArgumentException.class, () -> new Island.Area(0, 0, 9000, 1, 1, 80));
    }

    @Test
    void skyProblemIsStacklessAndEventsCarryActorAndCancelReason() {
        var problem = new SkyProblem("errors.denied", "build");
        assertEquals("errors.denied", problem.key());
        assertEquals(0, problem.getStackTrace().length);
        assertEquals("build", problem.values()[0]);

        UUID owner = UUID.randomUUID();
        var island = new Island(UUID.randomUUID(), owner, "I", new Island.Area(0, 0, 32, 3, 25, 80), "classic", 1L);
        var before = new Island(UUID.randomUUID(), owner, "Old", new Island.Area(0, 0, 32, 3, 25, 80), "classic", 0L);
        var changed = new SkyEvents.Changed(before, island, SkyEvents.Changed.Kind.CREATE, owner);
        assertEquals(owner, changed.actor());
        assertEquals(before, changed.before());
        assertEquals(island.region(), island.region());

        var op = new SkyEvents.Operation("spend", owner, island, CurrencyId.COINS, 100L, "test");
        op.cancel("blocked");
        assertTrue(op.isCancelled());
        assertEquals("blocked", op.cancelReason());
        assertThrows(IllegalArgumentException.class,
                () -> new SkyEvents.Operation("spend", owner, island, CurrencyId.COINS, -1L, "bad"));
        assertThrows(IllegalArgumentException.class,
                () -> new IslandQuestBridge.Scope(island.id(), owner, Set.of(owner), -1L));
    }

    @Test
    void gameModeProfileCodecsDecodeSharedGridPlacementAndBlueprintSections() {
        var grid = GameModeProfileCodecs.GRID_CODEC.decodeOrThrow(YamlLoader.parseString("""
                spacing: 48
                initial: 4
                maximum: 20
                base-y: 72
                """));
        assertEquals(new GameModeProfile.Grid(48, 4, 20, 72), grid);

        Spawn defaultSpawn = new Spawn(0, 1, 0, 0, 0);
        Placement defaultPlacement = GameModeProfileCodecs.defaultPlacement(defaultSpawn, true);
        var bpCodec = GameModeProfileCodecs.blueprintFieldsCodec("mode.title", "mode.desc", defaultPlacement);
        var fields = bpCodec.decodeOrThrow(YamlLoader.parseString("""
                icon: STONE
                price-minor: 250
                currency: ""
                placement:
                  glass-walls: false
                  wand: { material: STICK }
                """));
        var bp = GameModeProfileCodecs.compileBlueprint("demo", fields, List.of());
        assertEquals("demo", bp.id());
        assertEquals("mode.title", bp.display().titleKey());
        assertEquals("STONE", bp.display().icon());
        assertEquals(250L, bp.pricing().priceMinor());
        assertNull(bp.pricing().currency());
        assertEquals(defaultSpawn, bp.placement().spawn());
        assertTrue(bp.placement().detectBedrockAnchor());
        assertFalse(bp.placement().glassWalls());
        assertEquals(Material.STICK, bp.placement().wand().material());
    }
}
