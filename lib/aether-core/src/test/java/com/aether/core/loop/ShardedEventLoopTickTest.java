package com.aether.core.loop;

import com.aether.core.kernel.ResourceScope.Registration;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class ShardedEventLoopTickTest {
    private final ManualShardScheduler scheduler = new ManualShardScheduler();
    private final AtomicInteger errors = new AtomicInteger();

    @Test
    void evenlyStaggersMixedPeriodsOnOneClock() {
        try (var group = new ShardedEventLoopGroup(scheduler, 1, ex -> fail(ex))) {
            var key = UUID.randomUUID();
            int[] periods = {1, 2, 4, 5, 20};
            int[] runs = new int[periods.length];
            int[] last = new int[periods.length * 20];
            var tick = new AtomicInteger();
            for (int i = 0; i < last.length; i++) {
                int slot = i, kind = slot / 20, period = periods[kind];
                group.registerTick(key, period, () -> {
                    if (last[slot] != 0) assertEquals(period, tick.get() - last[slot]);
                    last[slot] = tick.get();
                    runs[kind]++;
                });
            }
            scheduler.dispatch();
            assertEquals(1, scheduler.clockStarts());
            for (int t = 1; t <= 80; t++) {
                tick.set(t);
                scheduler.onlyClock().run();
                for (int i = 0; i < periods.length; i++) assertEquals(t * 20 / periods[i], runs[i]);
            }
            for (int t : last) assertTrue(t > 60);
        }
    }

    @Test
    void firstSubscriptionOfEachShardStartsAtADifferentPhase() {
        var runs = new AtomicInteger();
        for (int i = 0; i < 4; i++) {
            try (var group = new ShardedEventLoopGroup(scheduler, 4, ex -> fail(ex))) {
                group.shardFor(i).registerTick(20, runs::incrementAndGet);
                scheduler.dispatch();
                for (int t = 0; t < 20; t++) {
                    scheduler.onlyClock().run();
                    assertEquals(t < i * 5 ? i : i + 1, runs.get());
                }
            }
        }
    }

    @Test
    void sparsePeriodsDoNotFlushEmptyFramesAndCanBeCancelledAcrossCycles() {
        try (var group = new ShardedEventLoopGroup(scheduler, 1, ex -> fail(ex))) {
            var loop = group.shardFor(0);
            assertThrows(IllegalArgumentException.class, () -> loop.registerTick(0, () -> {}));
            assertThrows(IllegalArgumentException.class, () -> loop.registerTick(-1, () -> {}));
            var flush = new AtomicInteger();
            var calls = new AtomicInteger();
            var second = new AtomicReference<Registration>();
            group.setFrameEndHook(flush::incrementAndGet);
            var first = loop.registerTick(Integer.MAX_VALUE, () -> {
                calls.incrementAndGet();
                second.get().close();
                second.set(loop.registerTick(2, calls::incrementAndGet));
            });
            second.set(loop.registerTick(5, () -> fail("cancelled before its turn")));
            scheduler.dispatch();
            scheduler.onlyClock().run();
            assertEquals(1, calls.get());
            scheduler.onlyClock().run();
            assertEquals(2, calls.get());
            int frames = flush.get();
            scheduler.onlyClock().run();
            assertEquals(frames, flush.get());
            scheduler.onlyClock().run();
            assertEquals(3, calls.get());
            first.close();
            second.get().close();
            scheduler.dispatch();
            assertEquals(0, scheduler.activeClocks());
            assertEquals(0, loop.registeredTickCount());
        }
    }

    @Test
    void oneClockPerActiveShardAndOneFlushPerFrame() {
        try (var group = new ShardedEventLoopGroup(scheduler, 2, ex -> errors.incrementAndGet())) {
            var loop = group.shardFor(0);
            var flushes = new AtomicInteger();
            group.setFrameEndHook(() -> {
                assertSame(loop, group.currentShard());
                flushes.incrementAndGet();
            });
            var ticks = new AtomicInteger();
            Registration first = loop.registerTick(1, () -> {
                assertTrue(loop.inEventLoop());
                throw new IllegalStateException("isolated");
            });
            Registration second = loop.registerTick(1, ticks::incrementAndGet);
            assertEquals(1, scheduler.pending());
            scheduler.dispatch();
            assertEquals(1, scheduler.clockStarts());
            assertEquals(2, loop.registeredTickCount());
            Runnable old = scheduler.onlyClock();
            old.run();
            assertEquals(1, errors.get());
            assertEquals(1, ticks.get());
            assertEquals(2, flushes.get());
            first.close();
            second.close();
            second.close();
            scheduler.dispatch();
            assertEquals(0, scheduler.activeClocks());
            assertEquals(0, loop.registeredTickCount());
            loop.registerTick(1, ticks::incrementAndGet);
            scheduler.dispatch();
            old.run();
            assertEquals(1, ticks.get());
            scheduler.onlyClock().run();
            assertEquals(2, ticks.get());
        }
        assertEquals(0, scheduler.activeClocks());
    }

    @Test
    void cancellationInsideTickSkipsCancelledSlotsWithoutSkippingTheTail() {
        try (var group = new ShardedEventLoopGroup(scheduler, 1, ex -> fail(ex))) {
            var first = new AtomicReference<Registration>();
            var next = new AtomicReference<Registration>();
            var tail = new AtomicInteger();
            var loop = group.shardFor(0);
            first.set(loop.registerTick(1, () -> {
                first.get().close();
                next.get().close();
                loop.registerTick(1, tail::incrementAndGet);
            }));
            next.set(loop.registerTick(1, () -> fail("cancelled")));
            loop.registerTick(1, tail::incrementAndGet);
            scheduler.dispatch();
            scheduler.onlyClock().run();
            assertEquals(1, tail.get());
            assertEquals(2, loop.registeredTickCount());
            scheduler.onlyClock().run();
            assertEquals(3, tail.get());
        }
    }

    @Test
    void immediateWorkDoesNotWaitForClockAndPulsesCoalesceWhileBusy() {
        try (var group = new ShardedEventLoopGroup(scheduler, 1, ex -> fail(ex))) {
            var tick = new AtomicInteger();
            var loop = group.shardFor(0);
            var cancelled = loop.registerTick(1, () -> fail("cancelled before first dispatch"));
            cancelled.close();
            loop.registerTick(1, tick::incrementAndGet);
            scheduler.dispatch();
            loop.execute(() -> {
                scheduler.onlyClock().run();
                scheduler.onlyClock().run();
                assertEquals(0, tick.get());
            });
            assertEquals(1, scheduler.pending());
            scheduler.dispatch();
            assertEquals(1, tick.get());
            assertEquals(0, scheduler.pending());
        }
    }

    @Test
    void tickAndCommandCanUseDifferentWorkersWithoutLeakingOwnership() throws Exception {
        try (var group = new ShardedEventLoopGroup(scheduler, 4, ex -> fail(ex));
             var other = new ShardedEventLoopGroup(scheduler, 4, ex -> fail(ex))) {
            UUID key = UUID.randomUUID();
            var caller = Thread.currentThread();
            var ticks = new AtomicInteger();
            group.executeFor(key, () -> {
                assertSame(caller, Thread.currentThread());
                assertSame(group.shardFor(key), group.currentShard());
                assertNull(other.currentShard());
            });
            group.registerTick(key, 1, () -> {
                assertNotSame(caller, Thread.currentThread());
                assertSame(group.shardFor(key), group.currentShard());
                assertNull(other.currentShard());
                ticks.incrementAndGet();
            });
            scheduler.dispatch();
            CompletableFuture.runAsync(() -> {
                scheduler.onlyClock().run();
                assertNull(ShardedEventLoop.current());
            }).get(3, TimeUnit.SECONDS);
            assertEquals(1, ticks.get());
            assertNull(group.currentShard());
        }
    }

    @Test
    void yieldsAfterEightFramesAndPreservesRequestOrder() throws Exception {
        try (var group = new ShardedEventLoopGroup(scheduler, 1, ex -> fail(ex))) {
            var loop = group.shardFor(0);
            var calls = new AtomicInteger();
            var flushes = new AtomicInteger();
            group.setFrameEndHook(flushes::incrementAndGet);
            for (int i = 0; i < 2050; i++) loop.execute(calls::incrementAndGet);
            var tail = loop.submit(calls::get, 3, TimeUnit.SECONDS);
            scheduler.dispatch();
            assertEquals(2048, calls.get());
            assertEquals(8, flushes.get());
            assertFalse(tail.isDone());
            scheduler.dispatch();
            assertEquals(2050, tail.get(1, TimeUnit.SECONDS));
            assertEquals(9, flushes.get());
            assertEquals(0, scheduler.pending());
        }
    }

    @Test
    void shutdownTakesBackCancelledCallbackAndRejectsLateWork() throws Exception {
        var group = new ShardedEventLoopGroup(scheduler, 1, ex -> fail(ex));
        var loop = group.shardFor(0);
        var calls = new AtomicInteger();
        var first = loop.submit(loop::inEventLoop, 3, TimeUnit.SECONDS);
        loop.execute(calls::incrementAndGet);
        group.close();
        group.termination().get(1, TimeUnit.SECONDS);
        assertTrue(first.get(1, TimeUnit.SECONDS));
        scheduler.dispatch();
        assertEquals(1, calls.get());
        assertThrows(RejectedExecutionException.class, () -> loop.execute(calls::incrementAndGet));
        assertThrows(RejectedExecutionException.class, () -> loop.registerTick(1, calls::incrementAndGet));
        assertTrue(loop.submit(calls::get, 1, TimeUnit.SECONDS).isCompletedExceptionally());
        assertFalse(loop.tryExecute(calls::incrementAndGet));
    }

    @Test
    void rejectedDispatchDoesNotPublishAndRejectedHandoffDrainsAcceptedWork() throws Exception {
        try (var group = new ShardedEventLoopGroup(scheduler, 1, ex -> errors.incrementAndGet())) {
            var loop = group.shardFor(0);
            var calls = new AtomicInteger();
            scheduler.reject = true;
            assertFalse(loop.tryExecute(() -> fail("rejected command ran")));
            scheduler.reject = false;
            for (int i = 0; i < 2051; i++) loop.execute(calls::incrementAndGet);
            scheduler.reject = true;
            scheduler.dispatch();
            group.termination().get(1, TimeUnit.SECONDS);
            assertEquals(2051, calls.get());
            assertEquals(2, errors.get());
            assertFalse(loop.isRunning());
        }
    }

    @Test
    void rejectedReleaseOwnsAnIsolatedFrameAndFlushesBeforeSubsequentDispatch() {
        try (var group = new ShardedEventLoopGroup(scheduler, 1, ex -> errors.incrementAndGet())) {
            var loop = group.shardFor(0);
            var events = new java.util.ArrayList<String>();
            group.setFrameEndHook(() -> events.add("flush"));
            scheduler.reject = true;
            loop.dispose(() -> {
                assertSame(loop, ShardedEventLoop.current());
                assertFalse(Thread.holdsLock(loop));
                events.add("dispose");
                scheduler.reject = false;
                loop.execute(() -> events.add("later"));
            });
            assertEquals(java.util.List.of("dispose", "flush"), events);
            assertNull(ShardedEventLoop.current());
            assertEquals(1, errors.get());
            scheduler.dispatch();
            assertEquals(java.util.List.of("dispose", "flush", "later", "flush"), events);
            assertTrue(loop.isRunning());
        }
    }

    @Test
    void rejectedTickCancellationReleasesClockWithoutWaitingForShutdown() {
        try (var group = new ShardedEventLoopGroup(scheduler, 1, ex -> errors.incrementAndGet())) {
            var loop = group.shardFor(0);
            var tick = loop.registerTick(10, () -> fail("cancelled tick"));
            scheduler.dispatch();
            scheduler.reject = true;
            tick.close();
            assertEquals(0, scheduler.activeClocks());
            assertEquals(0, loop.registeredTickCount());
            assertEquals(1, errors.get());
            assertTrue(loop.isRunning());
        }
    }

    @Test
    void fatalFailureRestoresContextAndReleasesClockAndCleanup() {
        var group = new ShardedEventLoopGroup(scheduler, 1, ex -> errors.incrementAndGet());
        var loop = group.shardFor(0);
        var cleaned = new AtomicInteger();
        loop.registerTick(1, () -> fail("clock should be cancelled"));
        loop.execute(() -> {
            loop.close();
            loop.dispose(cleaned::incrementAndGet);
            throw new AssertionError("fatal");
        });
        assertThrows(AssertionError.class, scheduler::dispatch);
        assertEquals(1, errors.get());
        assertNull(ShardedEventLoop.current());
        assertEquals(0, scheduler.activeClocks());
        assertEquals(1, cleaned.get());
        assertTrue(group.termination().isCompletedExceptionally());
    }

    @Test
    void expiredRequestsAreSkippedAndCleanupWaitsForRunningFrame() throws Exception {
        try (var group = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> fail(ex))) {
            var release = new CompletableFuture<Void>();
            var entered = new CountDownLatch(1);
            var done = new CountDownLatch(1);
            var ran = new AtomicInteger();
            var flushes = new AtomicInteger();
            group.setFrameEndHook(flushes::incrementAndGet);
            var loop = group.shardFor(0);
            try {
                loop.execute(() -> {
                    entered.countDown();
                    release.orTimeout(5, TimeUnit.SECONDS).join();
                });
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                var late = loop.submit(ran::incrementAndGet, 20, TimeUnit.MILLISECONDS);
                var error = assertThrows(ExecutionException.class, () -> late.get(2, TimeUnit.SECONDS));
                assertInstanceOf(TimeoutException.class, error.getCause());
                loop.close();
                loop.dispose(() -> {
                    assertEquals(1, flushes.get());
                    done.countDown();
                });
                assertEquals(1, done.getCount());
            } finally {
                release.complete(null);
            }
            assertTrue(done.await(2, TimeUnit.SECONDS));
            loop.termination().get(2, TimeUnit.SECONDS);
            assertEquals(0, ran.get());
        }
    }

    @Test
    void closeRacingProducersDrainsEveryAcceptedJobExactlyOnce() throws Exception {
        for (int round = 0; round < 20; round++) {
            var group = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> fail(ex));
            var loop = group.shardFor(0);
            var accepted = new AtomicInteger();
            var ran = new AtomicInteger();
            var active = new AtomicInteger();
            Runnable command = () -> {
                assertEquals(1, active.incrementAndGet());
                ran.incrementAndGet();
                active.decrementAndGet();
            };
            var producers = new CompletableFuture<?>[6];
            for (int i = 0; i < producers.length; i++) {
                producers[i] = CompletableFuture.runAsync(() -> {
                    for (int n = 0; n < 2000 && loop.tryExecute(command); n++) accepted.incrementAndGet();
                });
            }
            CompletableFuture.anyOf(producers).get(3, TimeUnit.SECONDS);
            group.close();
            CompletableFuture.allOf(producers).get(3, TimeUnit.SECONDS);
            group.termination().get(3, TimeUnit.SECONDS);
            assertEquals(accepted.get(), ran.get());
        }
    }

    @Test
    void groupRejectsInvalidDependenciesAndSizes() {
        assertThrows(NullPointerException.class, () -> new ShardedEventLoopGroup(null, 2, ex -> {}));
        assertThrows(NullPointerException.class, () -> new ShardedEventLoopGroup(scheduler, 2, null));
        assertThrows(IllegalArgumentException.class, () -> new ShardedEventLoopGroup(scheduler, -1, ex -> {}));
        assertThrows(IllegalArgumentException.class, () -> new ShardedEventLoopGroup(scheduler, 65, ex -> {}));
        try (var group = new ShardedEventLoopGroup(scheduler, 3, ex -> fail(ex))) {
            assertEquals(4, group.shardCount());
        }
    }

    @Test
    void timeoutCannotReverseAnAlreadyClaimedMutation() throws Exception {
        try (var group = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 1, ex -> fail(ex))) {
            var entered = new CountDownLatch(1);
            var commit = new CompletableFuture<Integer>();
            var work = group.shardFor(0).submit(() -> {
                entered.countDown();
                return commit.orTimeout(5, TimeUnit.SECONDS).join();
            }, 200, TimeUnit.MILLISECONDS);
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> work.get(250, TimeUnit.MILLISECONDS));
            } finally {
                commit.complete(1);
            }
            assertEquals(1, work.get(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void cancelledRequestNeverStartsAndFailurePreservesItsCause() {
        try (var group = new ShardedEventLoopGroup(scheduler, 1, ex -> fail(ex))) {
            var loop = group.shardFor(0);
            var cancelled = loop.submit(() -> fail("cancelled"), 3, TimeUnit.SECONDS);
            assertTrue(cancelled.cancel(false));
            var failure = new IllegalStateException("action failed");
            var rejected = loop.submit(() -> { throw failure; }, 3, TimeUnit.SECONDS);
            scheduler.dispatch();
            assertTrue(cancelled.isCancelled());
            assertSame(failure, rejected.exceptionNow());
        }
    }

    @Test
    void failedClockBindingAndRetiredStartupReleasePublishedResourcesOnce() {
        var released = new AtomicInteger();
        try (var group = new ShardedEventLoopGroup(scheduler, 1, ex -> errors.incrementAndGet())) {
            var loop = group.shardFor(0);
            scheduler.rejectClock = true;
            assertTrue(loop.tryStart(() -> loop.registerTick(5, () -> fail()), released::incrementAndGet));
            scheduler.dispatch();
            assertEquals(1, released.get());
            assertEquals(1, errors.get());
            assertEquals(0, loop.registeredTickCount());
            scheduler.rejectClock = false;
            assertTrue(loop.tryStart(() -> fail("retired setup ran"), released::incrementAndGet));
            loop.close();
            assertFalse(loop.tryStart(() -> fail(), released::incrementAndGet));
            assertEquals(3, released.get());
        }
    }
}
