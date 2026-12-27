package com.aether.sky.app.integration;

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
import java.util.UUID;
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
            default -> throw new AssertionError(m);
        });
        var sky = proxy(SkyService.class, (p, m, a) -> switch (m.getName()) {
            case "ready" -> true;
            case "text", "playerName" -> "label";
            case "worlds" -> List.of(world);
            case "islands" -> List.of(island);
            case "island" -> current.get();
            default -> throw new AssertionError(m);
        });
        var config = new SkyConfig.Integrations(true, "islands", "000000", "ffffff", 0.1, false, true, false);
        var polls = new AtomicInteger();
        var refresh = new AtomicReference<Runnable>();
        try (var backend = new WebMapService();
             var maps = new IslandMapMarkers(tasks::add, backend, sky, () -> config, () -> {
                 if (polls.incrementAndGet() != 1) return List.of();
                 refresh.get().run();
                 refresh.get().run();
                 assertTrue(tasks.isEmpty());
                 return List.of(new SkyService.MapPoi("poi", "world", 1, 2, 3, "spawn", "spawn"));
             })) {
            refresh.set(maps::refreshPois);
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
            maps.refreshPois();
        }
        tasks.removeFirst().run();
        assertEquals(4, polls.get());
        assertTrue(tasks.isEmpty());
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
