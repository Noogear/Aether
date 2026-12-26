package com.aether.sky.app;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class SkyPresenceTest {
    @Test void queuedRefreshReadsLatestStateAndSurvivesRetirementRejectionAndReentry() {
        var state = new SkyPresenceState();
        var queue = new java.util.ArrayDeque<Runnable>();
        var calls = new java.util.ArrayList<Integer>();
        var latest = new java.util.concurrent.atomic.AtomicInteger(1);
        java.util.function.BiConsumer<Runnable, Runnable> dispatch = (run, retire) -> queue.add(run);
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
}
