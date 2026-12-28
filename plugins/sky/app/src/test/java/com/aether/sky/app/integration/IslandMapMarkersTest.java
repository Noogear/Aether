package com.aether.sky.app.integration;

import com.aether.gameplay.map.MapMarkerSpec;
import com.aether.gameplay.map.WebMapService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents;
import com.aether.sky.api.SkyService;
import com.aether.sky.app.config.SkyConfig;
import net.kyori.adventure.key.Key;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class IslandMapMarkersTest {
    @Test
    void deleteSupersedesAnOldUpdateAndChangesDuringPoiScanScheduleOneMorePass() {
        var tasks = new ArrayList<Runnable>();
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "Island",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 7);
        var current = new AtomicReference<>(island);
        var worldId = UUID.randomUUID();
        var world = proxy(World.class, (p, m, a) -> switch (m.getName()) {
            case "getUID" -> worldId;
            case "key" -> Key.key("sky:world");
            case "getName" -> "world";
            case "getMinHeight" -> -64;
            case "getMaxHeight" -> 320;
            default -> throw new AssertionError(m);
        });
        var sky = proxy(SkyService.class, (p, m, a) -> switch (m.getName()) {
            case "ready" -> true;
            case "dimension" -> null;
            case "text", "playerName" -> "label";
            case "worlds" -> List.of(world);
            case "islands" -> List.of(island);
            case "island" -> current.get();
            default -> throw new AssertionError(m);
        });
        var config = new AtomicReference<>(new SkyConfig.Integrations(true, "islands", "000000", "ffffff", 0.1, false, true, false, SkyConfig.MapLabels.DEFAULT));
        var polls = new AtomicInteger();
        var refresh = new AtomicReference<Runnable>();
        try (var backend = new WebMapService();
             var maps = new IslandMapMarkers(tasks::add, backend, sky, config::get, () -> {
                 if (polls.incrementAndGet() != 1) return List.of();
                 refresh.get().run();
                 refresh.get().run();
                 assertTrue(tasks.isEmpty());
                 return List.of(new SkyService.MapPoi("poi", "world", 1, 2, 3, "spawn", "spawn"));
             }, () -> CompletableFuture.completedFuture(Map.of()))) {
            refresh.set(maps::refreshPois);
            maps.bindWorlds();
            maps.syncAll();
            tasks.removeFirst().run();
            assertEquals(1, backend.markerCount(worldId, "islands"));
            assertEquals(1, backend.markerCount(worldId, "islands-warps"));
            current.set(null);
            maps.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.DELETE, null));
            maps.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.RENAME, null));
            assertEquals(1, tasks.size());
            tasks.removeFirst().run();
            assertEquals(0, backend.markerCount(worldId, "islands"));
            assertEquals(0, backend.markerCount(worldId, "islands-warps"));
            assertEquals(2, polls.get());
            // RESTORE and RESET must both mark POIs dirty so undeleted/reset warps stay synced.
            current.set(island);
            maps.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.RESTORE, null));
            tasks.removeFirst().run();
            assertEquals(3, polls.get());
            maps.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.RESET, null));
            tasks.removeFirst().run();
            assertEquals(4, polls.get());
            config.set(new SkyConfig.Integrations(true, "other", "000000", "ffffff", 0.1, false, false, false,
                    new SkyConfig.MapLabels("Sky", "{owner} / {island}", "{owner}", true)));
            maps.syncAll();
            tasks.removeFirst().run();
            assertEquals(1, backend.markerSetCount());
            assertEquals(1, backend.markerCount(worldId, "other"));
            var marker = backend.snapshotAll().iterator().next().markers().get(island.id().toString());
            assertTrue(marker instanceof com.aether.gameplay.map.MapMarkerSpec.ExtrudeMarkerSpec);
            assertEquals("label / Island", marker.label());
            config.set(new SkyConfig.Integrations(false, "other", "000000", "ffffff", 0.1, false, false, false,
                    new SkyConfig.MapLabels("Sky", "{owner} / {island}", "{owner}", true)));
            maps.syncAll();
            tasks.removeFirst().run();
            assertEquals(0, backend.markerSetCount());
            maps.syncAll();
        }
        tasks.removeFirst().run();
        assertEquals(4, polls.get());
        assertTrue(tasks.isEmpty());
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    @Test void pendingOwnerNamesCannotPublishIntoAnotherGenerationAndOnlineNamesWin() {
        var tasks = new ArrayList<Runnable>();
        var owner = UUID.randomUUID();
        var island = new Island(UUID.randomUUID(), owner, "", new Island.Area(0, 0, 32, 3, 31, 80), "classic", 7);
        var worldId = UUID.randomUUID();
        var world = proxy(World.class, (p, m, a) -> switch (m.getName()) {
            case "getUID" -> worldId;
            case "key" -> Key.key("sky:world");
            case "getName" -> "world";
            case "getMinHeight" -> -64;
            case "getMaxHeight" -> 320;
            default -> throw new AssertionError(m);
        });
        var online = new AtomicReference<String>();
        var locked = new AtomicBoolean();
        var sky = proxy(SkyService.class, (p, m, a) -> switch (m.getName()) {
            case "ready" -> true;
            case "dimension" -> null;
            case "text" -> "label";
            case "playerName" -> online.get();
            case "worlds" -> List.of(world);
            case "islands" -> List.of(island);
            case "island" -> island;
            case "locked" -> locked.get();
            default -> throw new AssertionError(m);
        });
        var config = new SkyConfig.Integrations(true, "land", "#000000", "ffffff", 0.1, true, false, false,
                new SkyConfig.MapLabels("Sky", "{island} ({owner})", "Owner {owner}", false));
        var first = new CompletableFuture<Map<UUID, String>>();
        var second = new CompletableFuture<Map<UUID, String>>();
        var calls = new AtomicInteger();
        try (var backend = new WebMapService()) {
            var maps = new IslandMapMarkers(tasks::add, backend, sky, () -> config, List::of,
                    () -> calls.incrementAndGet() == 1 ? first : second);
            maps.bindWorlds();
            maps.syncAll();
            tasks.removeFirst().run();
            maps.retire();
            maps.bindWorlds();
            maps.syncAll();
            tasks.removeFirst().run();
            first.complete(Map.of(owner, "Stale"));
            assertTrue(tasks.isEmpty());
            second.complete(Map.of(owner, "Offline"));
            tasks.removeFirst().run();
            assertEquals("Owner Offline", marker(backend, island).label());
            online.set("Renamed");
            maps.syncAll();
            tasks.removeFirst().run();
            assertEquals(2, calls.get());
            assertEquals("Owner Renamed", marker(backend, island).label());
            locked.set(true);
            maps.changed(new SkyEvents.Changed(null, island, SkyEvents.Changed.Kind.SETTINGS, null));
            tasks.removeFirst().run();
            assertEquals(0, backend.markerCount(worldId, "land"));
            maps.syncAll();
            maps.close();
            assertEquals(0, backend.markerSetCount());
            tasks.removeFirst().run();
            assertEquals(0, backend.markerSetCount());
        }
    }

    private static MapMarkerSpec marker(WebMapService backend, Island island) {
        return backend.snapshotAll().iterator().next().markers().get(island.id().toString());
    }

    @Test void poiRejectsNonFiniteCoordinatesBeforePublication() {
        assertThrows(IllegalArgumentException.class, () -> new SkyService.MapPoi("poi", "world", Double.NaN, 0, 0, "a", ""));
        assertThrows(IllegalArgumentException.class, () -> new SkyService.MapPoi("poi", "world", 0, Double.NEGATIVE_INFINITY, 0, "a", ""));
        assertThrows(IllegalArgumentException.class, () -> new SkyService.MapPoi("poi", "world", 0, 0, Double.POSITIVE_INFINITY, "a", ""));
    }
}
