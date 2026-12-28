package com.aether.sky.app.runtime;

import java.util.UUID;
import com.aether.sky.api.SkyProblem;
import com.aether.engine.runtime.KeyedCoalescer;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;

final class IslandPresenceTest {
    @Test void changingIslandsDoesNotSerializeColdLoadsOrReplayOldPositions() {
        var io = new ArrayDeque<Runnable>();
        var entity = new ArrayDeque<Runnable>();
        var loads = new KeyedCoalescer.Loads<Integer, Integer>(io::add);
        var state = new PlayerPresenceState();
        var position = new AtomicInteger();
        var entered = new ArrayList<Integer>();
        for (int island : List.of(1, 1, 2)) {
            position.set(island);
            loads.async(island, () -> island).thenRun(() ->
                    state.refresh.submit(entity::add, () -> entered.add(position.get())));
        }
        assertEquals(2, io.size());
        io.removeLast().run();
        assertEquals(1, entity.size());
        io.removeFirst().run();
        assertEquals(1, entity.size());
        entity.removeFirst().run();
        assertEquals(List.of(2), entered);
        state.refresh.submit(entity::add, () -> fail("detached"));
        state.refresh.cancel();
        entity.removeFirst().run();
    }

    @Test void queuedRefreshReadsLatestStateAndSurvivesRetirementRejectionAndReentry() {
        var state = new PlayerPresenceState();
        var queue = new ArrayDeque<Runnable>();
        var calls = new ArrayList<Integer>();
        var latest = new AtomicInteger(1);
        BiConsumer<Runnable, Runnable> dispatch = (run, retire) -> queue.add(run);
        state.refresh.submit((run, retire) -> retire.run(), () -> fail("retired"));
        assertThrows(IllegalStateException.class, () -> state.refresh.submit((run, retire) -> {
            throw new IllegalStateException("stopped");
        }, () -> fail("rejected")));
        state.refresh.submit(dispatch, () -> {
            calls.add(latest.get());
            state.refresh.submit(dispatch, () -> calls.add(3));
        });
        latest.set(2);
        state.refresh.submit(dispatch, () -> fail("superseded"));
        assertEquals(1, queue.size());
        queue.removeFirst().run();
        queue.removeFirst().run();
        assertEquals(List.of(2, 3), calls);
        assertTrue(queue.isEmpty());
    }

    @Test void spawnExitIsDeliveredOnceAndStaysWithinTheSameWorld() {
        var state = new PlayerPresenceState();
        var world = UUID.randomUUID();
        state.remember(world, null, 8, 72, 12, false);
        assertFalse(state.leftSpawn(UUID.randomUUID()));
        assertTrue(state.leftSpawn(world));
        assertFalse(state.leftSpawn(world));
        state.remember(world, UUID.randomUUID(), 8, 72, 12, true);
        assertFalse(state.leftSpawn(world));
    }

    @Test void airborneMovementKeepsTheLastGroundedReturnPoint() {
        var state = new PlayerPresenceState();
        var world = UUID.randomUUID();
        var island = UUID.randomUUID();
        var level = (org.bukkit.World) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{org.bukkit.World.class}, (p, method, args) -> {
                    if (method.getName().equals("getUID")) return world;
                    throw new AssertionError(method);
                });
        var cursor = new org.bukkit.Location(level, 21, 40, 42);
        state.remember(world, island, 1, 82, 3, false);
        assertNull(state.previous(cursor, island));
        state.remember(world, island, 7, 65, 9, true);
        state.remember(world, island, 12, -80, 14, false);
        assertNull(state.previous(cursor, UUID.randomUUID()));
        assertSame(cursor, state.previous(cursor, island));
        assertEquals(7, cursor.getBlockX());
        assertEquals(65, cursor.getBlockY());
        assertEquals(9, cursor.getBlockZ());
    }

    @Test void zeroDaysDisablesRetentionAndInvalidSchedulesFailClosed() {
        long now = 2_000_000_000_000L;
        assertEquals(0, IslandRetention.cutoff(now, 0));
        assertEquals(now - 7 * 86_400_000L, IslandRetention.cutoff(now, 7));
        assertThrows(SkyProblem.class, () -> IslandRetention.cutoff(now, -1));
        assertThrows(SkyProblem.class, () -> IslandRetention.cutoff(now, Integer.MAX_VALUE));
    }
}
