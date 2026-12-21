package com.aether.engine.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class KeyedCoalescerTest {

    @Test
    void leadingModeCoalescesBurstIntoSingleExecutionWithLatestAction() {
        List<Runnable> scheduled = new ArrayList<>();
        List<String> executed = new ArrayList<>();

        try (KeyedCoalescer<String> coalescer = new KeyedCoalescer<>(
                200L, KeyedCoalescer.Mode.COALESCE_LEADING,
                (delay, task) -> { scheduled.add(task); return () -> scheduled.remove(task); }
        )) {
            coalescer.submit("island:1", () -> executed.add("v1"));
            coalescer.submit("island:1", () -> executed.add("v2"));
            coalescer.submit("island:1", () -> executed.add("v3"));
            assertEquals(1, scheduled.size());
            assertEquals(1, coalescer.pendingCount());

            scheduled.removeFirst().run();
            assertEquals(List.of("v3"), executed);
            assertEquals(0, coalescer.pendingCount());
        }
    }

    @Test
    void trailingDebounceCancelsPreviousTimerAndFlushAllExecutesSynchronously() {
        List<Runnable> activeTimers = new ArrayList<>();
        AtomicInteger cancels = new AtomicInteger();
        List<String> executed = new ArrayList<>();

        try (KeyedCoalescer<String> coalescer = new KeyedCoalescer<>(
                100L, KeyedCoalescer.Mode.DEBOUNCE_TRAILING,
                (delay, task) -> {
                    activeTimers.add(task);
                    return () -> { if (activeTimers.remove(task)) cancels.incrementAndGet(); };
                }
        )) {
            coalescer.submit("k1", () -> executed.add("first"));
            coalescer.submit("k1", () -> executed.add("second"));
            assertEquals(1, cancels.get());
            assertEquals(1, activeTimers.size());

            coalescer.submit("k2", () -> executed.add("other"));
            assertEquals(2, coalescer.flushAllNow());
            assertTrue(activeTimers.isEmpty());
            assertTrue(executed.contains("second"));
            assertTrue(executed.contains("other"));
        }
    }
}
