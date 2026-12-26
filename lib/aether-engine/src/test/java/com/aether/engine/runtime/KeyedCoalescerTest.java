package com.aether.engine.runtime;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class KeyedCoalescerTest {
    @Test
    void asyncFlightHoldsKeyThroughCancellationAndReleasesOnFailure() {
        var gate = new KeyedCoalescer.SingleFlight<String>();
        var source = new java.util.concurrent.CompletableFuture<Integer>();
        gate.run("a", () -> source).cancel(false);
        assertTrue(gate.busy("a"));
        assertTrue(gate.run("a", () -> source).isCompletedExceptionally());
        source.completeExceptionally(new IllegalStateException());
        assertFalse(gate.busy("a"));
        assertTrue(gate.run("a", () -> { throw new IllegalArgumentException(); }).isCompletedExceptionally());
        assertFalse(gate.busy("a"));
    }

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

    @Test
    void orderedWorkKeepsAcceptedOperationsThroughCancellationFailureAndReentry() {
        var ordered = new KeyedCoalescer.Ordered<String>();
        var gate = new java.util.concurrent.CompletableFuture<Integer>();
        var order = new ArrayList<String>();
        var first = ordered.submit("x", () -> gate);
        var second = ordered.submit("x", () -> {
            order.add("second");
            throw new IllegalArgumentException("failed during submission");
        });
        var third = ordered.submit("x", () -> {
            order.add("third");
            ordered.submit("x", () -> {
                order.add("nested");
                return java.util.concurrent.CompletableFuture.completedFuture(1);
            });
            order.add("before exit");
            return java.util.concurrent.CompletableFuture.completedFuture(2);
        });
        first.cancel(false);
        assertFalse(second.isDone());
        assertFalse(third.isDone());
        assertEquals(3, ordered.submit("y", () -> java.util.concurrent.CompletableFuture.completedFuture(3)).join());
        gate.completeExceptionally(new IllegalStateException());
        assertTrue(second.isCompletedExceptionally());
        assertEquals(2, third.join());
        assertEquals(List.of("second", "third", "before exit", "nested"), order);
    }


    @Test
    void rejectedTimerDoesNotPoisonTheKeyOrLetAnOldCallbackConsumeARetry() {
        var callbacks = new ArrayList<Runnable>();
        var calls = new AtomicInteger();
        try (var clock = new KeyedCoalescer<String>(50, KeyedCoalescer.Mode.COALESCE_LEADING, (delay, task) -> {
            callbacks.add(task);
            if (callbacks.size() == 1) throw new java.util.concurrent.RejectedExecutionException();
            return () -> callbacks.remove(task);
        })) {
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.RejectedExecutionException.class,
                    () -> clock.submit("a", calls::incrementAndGet));
            assertEquals(0, clock.pendingCount());
            clock.submit("a", calls::incrementAndGet);
            callbacks.getFirst().run();
            assertEquals(0, calls.get());
            callbacks.getLast().run();
            assertEquals(1, calls.get());
        }
    }

    @Test
    void loadsUnblockAllObserversAfterFailureAndRetryWithoutStaleResults() {
        var jobs = new ArrayList<Runnable>();
        var loads = new KeyedCoalescer.Loads<String, Integer>(jobs::add);
        var failure = new IllegalStateException("offline");
        var first = loads.async("id", () -> { throw failure; });
        var second = loads.async("id", () -> 7);
        assertEquals(1, jobs.size());
        jobs.removeFirst().run();
        assertTrue(first.isCompletedExceptionally());
        assertTrue(second.isCompletedExceptionally());
        var retry = loads.async("id", () -> 9);
        assertEquals(9, loads.claim("id", () -> 10));
        assertEquals(9, retry.resultNow());
        jobs.removeFirst().run();
        assertEquals(11, loads.claim("id", () -> 11));
    }

    @Test
    void orderedQueueDrainsLongInlineBacklogWithoutRecursiveCompletion() {
        var ordered = new KeyedCoalescer.Ordered<String>();
        var gate = new java.util.concurrent.CompletableFuture<Integer>();
        var end = ordered.submit("x", () -> gate);
        var count = new AtomicInteger();
        for (int i = 0; i < 4096; i++) {
            end = ordered.submit("x", () -> java.util.concurrent.CompletableFuture.completedFuture(count.incrementAndGet()));
        }
        gate.complete(0);
        assertEquals(4096, end.resultNow());
    }
}
