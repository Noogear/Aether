package com.aether.core.loop;

import com.aether.core.kernel.ResourceScope.Registration;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ShardedEventLoopTickTest {

    @Test
    void periodicTicksRunOnShardCoalesceFlushAndDetachCleanly() throws Exception {
        AtomicInteger flushCount = new AtomicInteger();
        AtomicInteger errors = new AtomicInteger();
        ShardedEventLoop loop = new ShardedEventLoop(
                0, "test-tick-shard", flushCount::incrementAndGet, ex -> errors.incrementAndGet(), 10_000_000L
        );
        loop.start();
        try {
            AtomicInteger ticksA = new AtomicInteger();
            AtomicInteger ticksB = new AtomicInteger();
            CountDownLatch reached = new CountDownLatch(1);

            Registration regA = loop.registerTick(() -> {
                assertTrue(loop.inEventLoop());
                if (ticksA.incrementAndGet() >= 5) {
                    reached.countDown();
                }
            });
            Registration regB = loop.registerTick(() -> {
                if (ticksB.incrementAndGet() == 2) {
                    throw new IllegalStateException("isolated failure");
                }
            });

            assertTrue(reached.await(2, TimeUnit.SECONDS), "Periodic tick should fire");
            assertEquals(1, errors.get(), "Single tick failure must be isolated via errorHandler");
            assertTrue(ticksB.get() >= 3, "Failing task must not stall subsequent ticks");
            assertTrue(flushCount.get() >= ticksA.get(), "Each tick frame must invoke frameEndHook");

            regA.close();
            regB.close();
            CountDownLatch synced = new CountDownLatch(1);
            loop.execute(synced::countDown);
            assertTrue(synced.await(2, TimeUnit.SECONDS));
            assertEquals(0, loop.registeredTickCount());

            int snapshotA = ticksA.get();
            Thread.sleep(40);
            assertEquals(snapshotA, ticksA.get(), "Cancelled task must not execute again");
        } finally {
            loop.close();
            assertTrue(loop.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void selfCancellationDuringTickDoesNotSkipSwappedTailTask() throws Exception {
        AtomicReference<Registration> firstRef = new AtomicReference<>();
        AtomicInteger secondRuns = new AtomicInteger();
        CountDownLatch secondRan = new CountDownLatch(3);
        ShardedEventLoop loop = new ShardedEventLoop(
                0, "test-self-cancel", null, ex -> {}, 10_000_000L
        );
        loop.start();
        try {
            firstRef.set(loop.registerTick(() -> {
                Registration reg = firstRef.get();
                if (reg != null) {
                    reg.close();
                }
            }));
            Registration second = loop.registerTick(() -> {
                secondRuns.incrementAndGet();
                secondRan.countDown();
            });
            assertTrue(secondRan.await(2, TimeUnit.SECONDS), "Tail task swapped into slot 0 must still execute");
            assertEquals(1, loop.registeredTickCount());
            second.close();
        } finally {
            loop.close();
            assertTrue(loop.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void executeWakesParkedTickShardImmediatelyWithoutWaitingForNextTick() throws Exception {
        ShardedEventLoop loop = new ShardedEventLoop(0, "test-wakeup", null, ex -> {}, 500_000_000L);
        loop.start();
        try {
            Registration tick = loop.registerTick(() -> {});
            // Ensure tick slot is mounted and shard is parked waiting for 500ms tick
            CountDownLatch mounted = new CountDownLatch(1);
            loop.execute(mounted::countDown);
            assertTrue(mounted.await(1, TimeUnit.SECONDS));
            Thread.sleep(20);

            long startNanos = System.nanoTime();
            AtomicLong elapsedNanos = new AtomicLong(-1L);
            CountDownLatch executed = new CountDownLatch(1);
            loop.execute(() -> {
                elapsedNanos.set(System.nanoTime() - startNanos);
                executed.countDown();
            });
            assertTrue(executed.await(1, TimeUnit.SECONDS));
            assertTrue(elapsedNanos.get() < TimeUnit.MILLISECONDS.toNanos(150),
                    "execute() must unpark immediately instead of waiting for 500ms tick: " + elapsedNanos.get());
            tick.close();
        } finally {
            loop.close();
            assertTrue(loop.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    void groupRegisterTickPinsToSameShardAsExecuteFor() throws Exception {
        try (ShardedEventLoopGroup group = new ShardedEventLoopGroup("test-group", 4, null, ex -> {})) {
            group.startAll();
            UUID owner = UUID.randomUUID();
            AtomicReference<Thread> execThread = new AtomicReference<>();
            AtomicReference<Thread> tickThread = new AtomicReference<>();
            CountDownLatch execLatch = new CountDownLatch(1);
            CountDownLatch tickLatch = new CountDownLatch(1);

            group.executeFor(owner, () -> {
                execThread.set(Thread.currentThread());
                execLatch.countDown();
            });
            Registration reg = group.registerTick(owner, () -> {
                tickThread.set(Thread.currentThread());
                tickLatch.countDown();
            });

            assertTrue(execLatch.await(2, TimeUnit.SECONDS));
            assertTrue(tickLatch.await(2, TimeUnit.SECONDS));
            assertNotNull(execThread.get());
            assertSame(execThread.get(), tickThread.get());
            reg.close();
        }
    }

    @Test
    void orderedRequestsDrainBeforeShutdownAndRejectLateWork() throws Exception {
        var loop = new ShardedEventLoop(0, "ordered", null, ex -> {});
        loop.start();
        var first = loop.submit(loop::inEventLoop, 5, TimeUnit.SECONDS);
        loop.close();
        assertTrue(first.get(2, TimeUnit.SECONDS));
        assertTrue(loop.submit(() -> 1, 5, TimeUnit.SECONDS).isCompletedExceptionally());
        assertTrue(loop.awaitTermination(2, TimeUnit.SECONDS));
    }

    @Test
    void expiredRequestsDoNotRunAndTeardownWaitsForTheLastFrame() throws Exception {
        var loop = new ShardedEventLoop(0, "late-request", null, ex -> {});
        var release = new java.util.concurrent.CompletableFuture<Void>();
        var done = new CountDownLatch(1);
        var ran = new AtomicInteger();
        loop.start();
        try {
            loop.execute(() -> release.orTimeout(4, TimeUnit.SECONDS).join());
            var late = loop.submit(ran::incrementAndGet, 20, TimeUnit.MILLISECONDS);
            org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> late.get(2, TimeUnit.SECONDS));
            loop.close();
            loop.dispose(done::countDown);
            assertEquals(1, done.getCount());
        } finally {
            release.complete(null);
            loop.close();
        }
        assertTrue(done.await(2, TimeUnit.SECONDS));
        assertTrue(loop.awaitTermination(2, TimeUnit.SECONDS));
        assertEquals(0, ran.get());
    }

    @Test
    void publicLoopAndGroupConstructorsFailFastOnNullBoundaryArgs() {
        assertThrows(NullPointerException.class, () -> new ShardedEventLoop(0, null, null, ex -> {}));
        assertThrows(NullPointerException.class, () -> new ShardedEventLoop(0, "loop", null, null));
        assertThrows(NullPointerException.class, () -> new ShardedEventLoopGroup(null, 2, null, ex -> {}));
        assertThrows(NullPointerException.class, () -> new ShardedEventLoopGroup("grp", 2, null, null));
    }
}
