package com.aether.sky.addon.decor;

import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DecorPluginTest {
    @Test
    void onlyGuidesCanUseAnEmptyDefaultLabel() {
        var cfg = new DecorPlugin.Config(32, 0, 8, false, Set.of(DecorPlugin.Action.values()));
        DecorPlugin.validateFields(cfg, DecorPlugin.Action.INTRO, "", "", "");
        assertThrows(SkyProblem.class, () -> DecorPlugin.validateFields(cfg, DecorPlugin.Action.TEXT, "", "", ""));
        assertThrows(SkyProblem.class, () -> DecorPlugin.validateFields(cfg, DecorPlugin.Action.MENU, "123456789", "", ""));
        assertThrows(SkyProblem.class, () -> DecorPlugin.validateFields(cfg, DecorPlugin.Action.TRAVEL, "a\nb", "", ""));
    }

    @Test
    void restoreDoesNotEagerlySpawnEmptyIslandAndLifecycleClearsStateCleanly() {
        UUID islandId = UUID.randomUUID();
        var island = new Island(islandId, UUID.randomUUID(), "home",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
        Set<UUID> occupied = new java.util.HashSet<>();
        var sky = (SkyService) Proxy.newProxyInstance(SkyService.class.getClassLoader(), new Class<?>[]{SkyService.class},
                (p, m, a) -> switch (m.getName()) {
                    case "ready" -> true;
                    case "island" -> island;
                    case "occupiedIslands" -> Set.copyOf(occupied);
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        Map<UUID, Map<UUID, DecorPlugin.Element>> elements = new ConcurrentHashMap<>();
        UUID elemId = UUID.randomUUID();
        elements.computeIfAbsent(islandId, ignored -> new ConcurrentHashMap<>()).put(elemId,
                new DecorPlugin.Element(elemId, islandId, new IslandSpot("world", 0, 64, 0, 0, 0),
                        DecorPlugin.Action.TEXT, "hi", Component.text("hi"), "", "", UUID.randomUUID()));
        var cfg = new DecorPlugin.Config(32, 1.4, 96, false, Set.of(DecorPlugin.Action.values()));
        var scenes = new DecorScenes(null, sky, elements, () -> cfg);

        // RESTORE with no online players must keep lazy spawning intact (markSpawned returns true -> wasn't spawned).
        scenes.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.RESTORE, null));
        assertTrue(scenes.markSpawned(islandId));

        occupied.add(islandId);
        scenes.sweepIdle();
        scenes.sweepIdle();
        assertFalse(scenes.markSpawned(islandId));
        occupied.clear();
        scenes.sweepIdle();
        scenes.sweepIdle();
        assertTrue(scenes.markSpawned(islandId));

        // DELETE hides and unmarks spawned without removing DB-backed memory elements (for undelete).
        scenes.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.DELETE, null));
        assertTrue(elements.containsKey(islandId));
        assertTrue(scenes.markSpawned(islandId));

        // PURGE forgets both spawned flag and memory elements.
        scenes.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.PURGE, null));
        assertFalse(elements.containsKey(islandId));
        assertEquals(0, elements.size());

        // resetAll clears all elements cleanly for idempotent reload.
        elements.computeIfAbsent(islandId, ignored -> new ConcurrentHashMap<>()).put(elemId,
                new DecorPlugin.Element(elemId, islandId, new IslandSpot("world", 0, 64, 0, 0, 0),
                        DecorPlugin.Action.TEXT, "hi", Component.text("hi"), "", "", UUID.randomUUID()));
        scenes.resetAll();
        assertTrue(elements.isEmpty());
    }
}
