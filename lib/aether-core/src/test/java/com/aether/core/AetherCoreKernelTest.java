package com.aether.core;

import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.core.io.AtomicFiles;
import com.aether.core.kernel.ComponentContainer;
import com.aether.core.kernel.ComponentContext;
import com.aether.core.kernel.ComponentLifecycle;
import com.aether.core.kernel.ReloadReport;
import com.aether.core.kernel.Reloadable;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.core.spatial.PackedPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherCoreKernelTest {

    @Test
    void hierarchicalContainerStartsInPriorityOrderAndClosesLifo() {
        List<String> events = new ArrayList<>();
        try (ComponentContainer root = ComponentContainer.root("AetherLib", ex -> {
            throw new AssertionError("Unexpected error", ex);
        })) {
            root.register(String.class, "shared-engine");
            try (ComponentContainer child = root.createChild("DemoPlugin", ex -> {
                throw new AssertionError("Unexpected child error", ex);
            })) {
                ComponentLifecycle late = new ComponentLifecycle() {
                    @Override public int priority() { return 20; }
                    @Override public void onStart(ComponentContext ctx) {
                        assertEquals("shared-engine", ctx.get(String.class));
                        events.add("start-late");
                        ctx.scope().onClose(() -> events.add("scope-late"));
                    }
                    @Override public void onStop() { events.add("stop-late"); }
                };
                ComponentLifecycle early = new ComponentLifecycle() {
                    @Override public int priority() { return 5; }
                    @Override public void onStart(ComponentContext ctx) { events.add("start-early"); }
                    @Override public void onStop() { events.add("stop-early"); }
                };
                child.start(List.of(late, early));
            }
        }
        assertEquals(List.of("start-early", "start-late", "stop-late", "stop-early", "scope-late"), events);
    }

    @Test
    void reloadAbortsPreviousPreparedItemsOnFailure() {
        AtomicInteger aborted = new AtomicInteger();
        try (ComponentContainer root = ComponentContainer.root("ReloadTest", ex -> {})) {
            Reloadable first = new Reloadable() {
                @Override public String reloadName() { return "first"; }
                @Override public Prepared prepareReload() {
                    return new Prepared() {
                        @Override public void commit() {}
                        @Override public void abort() { aborted.incrementAndGet(); }
                    };
                }
            };
            Reloadable failing = new Reloadable() {
                @Override public String reloadName() { return "failing"; }
                @Override public Prepared prepareReload() {
                    throw new IllegalArgumentException("bad yaml");
                }
            };
            root.start(List.of(first, failing));
            ReloadReport report = root.reloadAll();
            ReloadReport.Failure failure = assertInstanceOf(ReloadReport.Failure.class, report);
            assertEquals("prepare", failure.phase());
            assertEquals(1, aborted.get());
        }
    }

    @Test
    void shardedEventLoopOwnsOnlyItsDispatchScopeAndFiresFrameEnd() throws Exception {
        AtomicInteger frameEnds = new AtomicInteger();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Boolean> ownedInside = new AtomicReference<>(false);

        try (ShardedEventLoopGroup group = new ShardedEventLoopGroup(
                TestShardScheduler.INSTANCE, 4, ex -> {
            throw new AssertionError(ex);
        })) {
            group.setFrameEndHook(frameEnds::incrementAndGet);
            assertNull(group.currentShard());
            group.executeFor(UUID.randomUUID(), () -> {
                ownedInside.set(group.currentShard() != null);
                latch.countDown();
            });
            assertTrue(latch.await(3, TimeUnit.SECONDS));
            group.close();
            group.termination().get(3, TimeUnit.SECONDS);
        }
        assertTrue(ownedInside.get());
        assertEquals(1, frameEnds.get());
    }

    @Test
    void virtualThreadBackgroundIoExecutorIsolatesDomainBulkheadsAndDrainsIndependently() throws Exception {
        BackgroundIoExecutor root = new BackgroundIoExecutor("aether-io", 8);
        try {
            BackgroundIoExecutor dbLane = root.lane(BackgroundIoExecutor.IoDomain.DATABASE);
            BackgroundIoExecutor diskLane = root.lane(BackgroundIoExecutor.IoDomain.DISK);
            BackgroundIoExecutor slowNet = root.bulkhead("slow-net", 2);

            String dbThreadName = dbLane.supply(() -> {
                assertTrue(Thread.currentThread().isVirtual());
                return Thread.currentThread().getName();
            }).get(3, TimeUnit.SECONDS);
            assertTrue(dbThreadName.startsWith("aether-io-db-"));
            assertTrue(diskLane.supply(() -> Thread.currentThread().getName()).get(3, TimeUnit.SECONDS).startsWith("aether-io-disk-"));

            // Saturate slow-net completely -> DB lane must stay 100% unblocked!
            CountDownLatch slowEntered = new CountDownLatch(2);
            CountDownLatch releaseSlow = new CountDownLatch(1);
            var s1 = slowNet.run(() -> { slowEntered.countDown(); awaitLatch(releaseSlow); });
            var s2 = slowNet.run(() -> { slowEntered.countDown(); awaitLatch(releaseSlow); });
            assertTrue(slowEntered.await(3, TimeUnit.SECONDS));
            assertEquals(0, slowNet.availablePermits());

            List<java.util.concurrent.CompletableFuture<Integer>> dbFutures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                int v = i;
                dbFutures.add(dbLane.supply(() -> v * 2));
            }
            for (int i = 0; i < 4; i++) {
                assertEquals(i * 2, dbFutures.get(i).get(2, TimeUnit.SECONDS));
            }
            releaseSlow.countDown();
            s1.get(3, TimeUnit.SECONDS);
            s2.get(3, TimeUnit.SECONDS);

            // Closing child bulkhead drains only itself without affecting parent or sibling lanes
            slowNet.close();
            assertTrue(slowNet.isShutdown());
            assertFalse(root.isShutdown());
            assertFalse(dbLane.isShutdown());
            assertEquals(42, dbLane.supply(() -> 42).get(3, TimeUnit.SECONDS));
        } finally {
            root.close();
        }
        assertTrue(root.isShutdown());
    }

    @Test
    void interruptedShutdownStillCompletesAcceptedExecutorCommands() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var io = new BackgroundIoExecutor("accepted", 1);
        try {
            io.execute(() -> {
                entered.countDown();
                awaitLatch(release);
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var queued = java.util.concurrent.CompletableFuture.supplyAsync(() -> 42, io);
            Thread.currentThread().interrupt();
            io.close();
            assertTrue(Thread.interrupted());
            release.countDown();
            assertEquals(42, queued.get(3, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            io.close();
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void packedPosRoundTripsNegativeAndExtremeCoordinates() {
        int[][] blockCases = {
                {0, 0, 0},
                {-1, -64, -1},
                {29_999_999, 319, -29_999_999},
                {-123456, 2047, 654321},
                {42, -2048, -999}
        };
        for (int[] c : blockCases) {
            long packed = PackedPos.packBlock(c[0], c[1], c[2]);
            assertEquals(c[0], PackedPos.blockX(packed));
            assertEquals(c[1], PackedPos.blockY(packed));
            assertEquals(c[2], PackedPos.blockZ(packed));
        }
        long chunk = PackedPos.packChunk(-12345, 67890);
        assertEquals(-12345, PackedPos.chunkX(chunk));
        assertEquals(67890, PackedPos.chunkZ(chunk));

        long fromBlock = PackedPos.packChunkFromBlock(-17, 32);
        assertEquals(-2, PackedPos.chunkX(fromBlock));
        assertEquals(2, PackedPos.chunkZ(fromBlock));

        int[][] sectionCases = {
                {0, 0, 0},
                {-1, -4, -1},
                {1_875_000, 19, -1_875_000},
                {2_097_151, 524_287, -2_097_152},
                {-2_097_152, -524_288, 2_097_151}
        };
        for (int[] s : sectionCases) {
            long sec = PackedPos.packSection(s[0], s[1], s[2]);
            assertEquals(s[0], PackedPos.sectionX(sec));
            assertEquals(s[1], PackedPos.sectionY(sec));
            assertEquals(s[2], PackedPos.sectionZ(sec));
        }
    }

    @Test
    void atomicFilesWritesStagesCommitsAndCleansUpOnFailure(@TempDir Path tempDir) throws Exception {
        Path nested = tempDir.resolve("nested/sub/state.dat");
        byte[] initial = "v1-payload".getBytes(StandardCharsets.UTF_8);
        AtomicFiles.writeAtomic(nested, initial);
        assertArrayEquals(initial, Files.readAllBytes(nested));
        try (var list = Files.list(nested.getParent())) {
            assertEquals(1, list.count());
        }

        byte[] updated = "v2-updated-payload".getBytes(StandardCharsets.UTF_8);
        AtomicFiles.writeAtomicUnchecked(nested, updated);
        assertArrayEquals(updated, Files.readAllBytes(nested));

        byte[] stagedPayload = "v3-staged".getBytes(StandardCharsets.UTF_8);
        Path staged = AtomicFiles.stageTemp(nested, stagedPayload);
        assertTrue(Files.isRegularFile(staged));
        AtomicFiles.commitStaged(staged, nested);
        assertFalse(Files.exists(staged));
        assertArrayEquals(stagedPayload, Files.readAllBytes(nested));

        // Failing commit onto a non-empty directory must throw IOException and clean up staged temp file
        Path blockingDir = tempDir.resolve("non-empty-dir");
        Files.createDirectories(blockingDir);
        Files.writeString(blockingDir.resolve("keep.txt"), "keep", StandardCharsets.UTF_8);
        Path failingStage = AtomicFiles.stageTemp(blockingDir, initial);
        assertThrows(IOException.class, () -> AtomicFiles.commitStaged(failingStage, blockingDir));
        assertFalse(Files.exists(failingStage));

        assertTrue(AtomicFiles.deleteQuietly(nested));
        assertFalse(AtomicFiles.deleteQuietly(nested));
    }

    @Test
    void resourceScopeAutoDetachesClosedHandlesAndContainerDeduplicatesReloadables() throws Exception {
        AtomicInteger closeCount = new AtomicInteger();
        try (ResourceScope scope = new ResourceScope(ex -> {
            throw new AssertionError(ex);
        })) {
            AutoCloseable shortLived = scope.register(closeCount::incrementAndGet);
            assertEquals(1, scope.size());
            shortLived.close();
            shortLived.close(); // idempotent
            assertEquals(0, scope.size());
            assertEquals(1, closeCount.get());
        }
        assertEquals(1, closeCount.get());

        AtomicInteger reloads = new AtomicInteger();
        class SelfRegisteredComponent implements ComponentLifecycle, Reloadable {
            @Override public void onStart(ComponentContext ctx) { ctx.register(SelfRegisteredComponent.class, this); }
            @Override public String reloadName() { return "self"; }
            @Override public Prepared prepareReload() { return reloads::incrementAndGet; }
        }
        try (ComponentContainer container = ComponentContainer.root("Dedup", ex -> {
            throw new AssertionError(ex);
        })) {
            container.start(List.of(new SelfRegisteredComponent()));
            ReloadReport report = container.reloadAll();
            ReloadReport.Success ok = assertInstanceOf(ReloadReport.Success.class, report);
            assertEquals(1, ok.reloadedCount());
            assertEquals(1, reloads.get());

            // registerScoped must also remove Reloadable when child scope closes
            AtomicInteger childReloads = new AtomicInteger();
            Reloadable childReloadable = new Reloadable() {
                @Override public String reloadName() { return "scoped-child"; }
                @Override public Prepared prepareReload() { return childReloads::incrementAndGet; }
            };
            try (ResourceScope childScope = new ResourceScope(ex -> { throw new AssertionError(ex); })) {
                container.registerScoped(Reloadable.class, childReloadable, childScope);
                assertEquals(2, assertInstanceOf(ReloadReport.Success.class, container.reloadAll()).reloadedCount());
                assertEquals(1, childReloads.get());
            }
            assertEquals(1, assertInstanceOf(ReloadReport.Success.class, container.reloadAll()).reloadedCount());
            assertEquals(1, childReloads.get());
        }
    }

    @Test
    void asyncReloadSerializesConcurrentCallsAllowsMultipleReloadablesAndAbortsOnClose() throws Exception {
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("reload-test-io", 8)) {
            // 1. Multiple Reloadables via registerReloadable + strict mutual exclusion
            AtomicInteger active = new AtomicInteger();
            AtomicInteger maxConcurrent = new AtomicInteger();
            AtomicInteger commits = new AtomicInteger();
            try (ComponentContainer container = ComponentContainer.root("MultiReload", ex -> { throw new AssertionError(ex); })) {
                for (int i = 0; i < 3; i++) {
                    String name = "pack-" + i;
                    com.aether.core.kernel.StageId stage = com.aether.core.kernel.StageId.of(name);
                    java.util.Set<com.aether.core.kernel.StageId> deps = i == 0
                            ? java.util.Set.of()
                            : java.util.Set.of(com.aether.core.kernel.StageId.of("pack-" + (i - 1)));
                    container.registerReloadable(new Reloadable() {
                        @Override public String reloadName() { return name; }
                        @Override public com.aether.core.kernel.StageId stage() { return stage; }
                        @Override public java.util.Set<com.aether.core.kernel.StageId> dependsOn() { return deps; }
                        @Override public Prepared prepareReload() throws Exception {
                            int now = active.incrementAndGet();
                            maxConcurrent.accumulateAndGet(now, Math::max);
                            Thread.sleep(15);
                            active.decrementAndGet();
                            return commits::incrementAndGet;
                        }
                    });
                }
                var f1 = container.reloadAllAsync(io);
                var f2 = container.reloadAllAsync(io);
                ReloadReport r1 = f1.get(5, TimeUnit.SECONDS);
                ReloadReport r2 = f2.get(5, TimeUnit.SECONDS);
                assertInstanceOf(ReloadReport.Success.class, r1);
                assertInstanceOf(ReloadReport.Success.class, r2);
                assertEquals(1, maxConcurrent.get());
                assertEquals(6, commits.get());
            }

            // 2. Closing container mid-prepare must abort prepared items and NEVER commit
            CountDownLatch enteredPrepare = new CountDownLatch(1);
            CountDownLatch allowProceed = new CountDownLatch(1);
            AtomicInteger lateCommits = new AtomicInteger();
            AtomicInteger lateAborts = new AtomicInteger();
            ComponentContainer closing = ComponentContainer.root("CloseRace", ex -> { throw new AssertionError(ex); });
            closing.registerReloadable(new Reloadable() {
                @Override public String reloadName() { return "slow-io"; }
                @Override public Prepared prepareReload() throws Exception {
                    enteredPrepare.countDown();
                    assertTrue(allowProceed.await(5, TimeUnit.SECONDS));
                    return new Prepared() {
                        @Override public void commit() { lateCommits.incrementAndGet(); }
                        @Override public void abort() { lateAborts.incrementAndGet(); }
                    };
                }
            });
            var inFlight = closing.reloadAllAsync(io);
            assertTrue(enteredPrepare.await(3, TimeUnit.SECONDS));
            closing.close(); // must not hang waiting on prepareReload!
            allowProceed.countDown();
            ReloadReport.Failure closedFail = assertInstanceOf(ReloadReport.Failure.class, inFlight.get(5, TimeUnit.SECONDS));
            assertEquals("closed", closedFail.phase());
            assertEquals(0, lateCommits.get());
            assertEquals(1, lateAborts.get());
        }
    }

    @Test
    void failedAttachReleasesPublicationAndFailedSubscriptionIsNotRetained() {
        try (var root = ComponentContainer.root("watch", ex -> { throw new AssertionError(ex); })) {
            var reject = root.watchService(String.class, value -> { throw new IllegalStateException(value); });
            assertThrows(IllegalStateException.class, () -> root.register(String.class, "failed"));
            assertNull(root.find(String.class));
            reject.close();
            try (var first = new ResourceScope(ex -> { throw new AssertionError(ex); })) {
                root.registerScoped(String.class, "old", first);
                assertThrows(IllegalStateException.class, () -> root.watchService(String.class, value -> {
                    throw new IllegalStateException(value);
                }));
            }
            root.register(String.class, "new");
            assertEquals("new", root.get(String.class));
        }
    }

    @Test
    void watchServiceSupportsBothRegistrationOrdersAndDetachesOnScopeOrWatcherClose() {
        List<String> events = new ArrayList<>();
        try (ComponentContainer root = ComponentContainer.root("WatchTest", ex -> {
            throw new AssertionError(ex);
        })) {
            // 1. Watch before registerScoped
            ResourceScope.Registration earlyWatch = root.watchService(String.class, val -> {
                events.add("attach:" + val);
                return () -> events.add("detach:" + val);
            });
            try (ResourceScope ownerScope = new ResourceScope(ex -> { throw new AssertionError(ex); })) {
                root.registerScoped(String.class, "svc-a", ownerScope);
                assertEquals(List.of("attach:svc-a"), events);
            }
            assertEquals(List.of("attach:svc-a", "detach:svc-a"), events);

            // 2. Register before watch, then close watcher directly
            try (ResourceScope ownerScope = new ResourceScope(ex -> { throw new AssertionError(ex); })) {
                root.registerScoped(String.class, "svc-b", ownerScope);
                assertEquals(List.of("attach:svc-a", "detach:svc-a", "attach:svc-b"), events);
                ResourceScope.Registration lateWatch = root.watchService(String.class, val -> {
                    events.add("late-attach:" + val);
                    return () -> events.add("late-detach:" + val);
                });
                assertEquals("late-attach:svc-b", events.getLast());
                lateWatch.close();
                assertEquals("late-detach:svc-b", events.getLast());
            }
            assertEquals("detach:svc-b", events.getLast());
            earlyWatch.close();
        }
    }

    @Test
    void hierarchicalContainerFindsAcrossMultipleLevelsAndFailsFastOnNullBoundaryArgs() {
        try (ComponentContainer root = ComponentContainer.root("Root", ex -> { throw new AssertionError(ex); });
             ComponentContainer mid = root.createChild("Mid", ex -> { throw new AssertionError(ex); });
             ComponentContainer leaf = mid.createChild("Leaf", ex -> { throw new AssertionError(ex); })) {
            root.register(String.class, "root-svc");
            root.register(Integer.class, 42);
            mid.register(String.class, "mid-svc");

            assertEquals("mid-svc", leaf.find(String.class));
            assertEquals(Integer.valueOf(42), leaf.find(Integer.class));
            assertThrows(NullPointerException.class, () -> leaf.find(null));
            assertThrows(NullPointerException.class, () -> root.reloadPluginAsync(null, Runnable::run));
        }
    }

    @Test
    void queuedWorkersDrainBeforeStoreAndConnectionPool() throws Exception {
        var steps = new java.util.concurrent.ConcurrentLinkedQueue<String>();
        var container = ComponentContainer.root("shutdown", error -> { throw new AssertionError(error); });
        var lane = container.workScope().own(new BackgroundIoExecutor("drain", 1));
        container.scope().onClose(() -> steps.add("pool"));
        container.scope().onClose(() -> steps.add("store"));
        var wait = new CountDownLatch(1);
        lane.run(() -> {
            try {
                if (wait.await(3, TimeUnit.SECONDS)) steps.add("write");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        });
        container.workScope().onClose(() -> {
            steps.add("retire");
            wait.countDown();
        });
        container.close();
        assertEquals(List.of("retire", "write", "store", "pool"), List.copyOf(steps));
        assertTrue(lane.isShutdown());
    }
}
