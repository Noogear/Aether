package com.aether.core.kernel;

import com.aether.core.exec.BackgroundIoExecutor;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ReloadGraphTest {

    private static Reloadable.Durable terminal(java.util.concurrent.Executor lane, Runnable action) {
        return new Reloadable.Durable() {
            @Override public java.util.concurrent.Executor commitExecutor() { return lane; }
            @Override public void commit() { action.run(); }
        };
    }

    @Test
    void durableStageCannotBeMovedBehindItsConsumers() {
        var commits = new AtomicInteger();
        var first = participant("first", StageId.CORE_CONFIG, Set.of(),
                _ -> terminal(Runnable::run, commits::incrementAndGet));
        var second = participant("second", StageId.VIEWS, Set.of(StageId.CORE_CONFIG),
                _ -> commits::incrementAndGet);
        try (var scope = new ResourceScope(error -> { throw new AssertionError(error); })) {
            var report = ReloadGraph.execute(List.of(second, first), scope, Runnable::run, new Object(),
                    () -> false, "closed", _ -> {}, null);
            assertEquals("plan", assertInstanceOf(ReloadReport.Failure.class, report).phase());
            assertEquals(0, commits.get());
        }
    }

    @Test
    void durableCommitRunsOnItsLaneAndObserverFailuresDoNotUndoIt() {
        var writes = new AtomicInteger();
        var errors = new AtomicInteger();
        try (var db = new BackgroundIoExecutor("reload-db", 1);
             var scope = new ResourceScope(error -> { throw new AssertionError(error); })) {
            var last = participant("last", StageId.DOMAIN_CONTENT, Set.of(), _ -> terminal(db, () -> {
                assertEquals(1, db.activeCount());
                writes.incrementAndGet();
            }));
            var report = ReloadGraph.execute(List.of(last), scope, Runnable::run, new Object(),
                    () -> false, "closed", _ -> errors.incrementAndGet(), () -> { throw new IllegalStateException("observer"); });
            assertInstanceOf(ReloadReport.Success.class, report);
            assertEquals(1, errors.get());
            assertEquals(1, writes.get());
        }
    }

    @Test
    void singleWorkerCanCommitButInvalidCommitPlansDoNotPublish() throws Exception {
        var writes = new AtomicInteger();
        try (var db = new BackgroundIoExecutor("reload-single", 1);
             var scope = new ResourceScope(error -> { throw new AssertionError(error); })) {
            var first = participant("first", StageId.CORE_CONFIG, Set.of(), _ -> terminal(db, writes::incrementAndGet));
            var second = participant("second", StageId.VIEWS, Set.of(), _ -> terminal(db, writes::incrementAndGet));
            var refused = participant("refused", StageId.VIEWS, Set.of(), _ -> terminal(task -> {
                throw new java.util.concurrent.RejectedExecutionException();
            }, writes::incrementAndGet));
            for (var invalid : List.of(List.of(first, second), List.of(refused))) {
                var report = ReloadGraph.execute(invalid, scope, db, new Object(), () -> false, "closed", _ -> {}, null);
                assertEquals("plan", assertInstanceOf(ReloadReport.Failure.class, report).phase());
            }
            assertEquals(0, writes.get());
            var report = db.supply(() -> ReloadGraph.execute(List.of(first), scope, db, new Object(),
                    () -> false, "closed", _ -> {}, null)).get(5, TimeUnit.SECONDS);
            assertInstanceOf(ReloadReport.Success.class, report);
            assertEquals(1, writes.get());
        }
    }

    @Test
    void durableTransactionNeverRunsBeforeAFailingParticipant() {
        var writes = new AtomicInteger();
        Reloadable database = participant("db", StageId.CORE_CONFIG, Set.of(),
                _ -> terminal(Runnable::run, writes::incrementAndGet));
        Reloadable later = participant("later", StageId.VIEWS, Set.of(),
                _ -> () -> { throw new IllegalStateException("rejected"); });
        try (var scope = new ResourceScope(err -> { throw new AssertionError(err); })) {
            var report = ReloadGraph.execute(List.of(database, later), scope, Runnable::run, new Object(),
                    () -> false, "closed", _ -> {}, null);
            assertInstanceOf(ReloadReport.Failure.class, report);
            assertEquals(0, writes.get());
        }
    }

    @Test
    void detectsStageCyclesAndThrowsCycleException() {
        Reloadable a = participant("a", StageId.LOCALE, Set.of(StageId.VIEWS), _ -> () -> {});
        Reloadable b = participant("b", StageId.VIEWS, Set.of(StageId.LOCALE), _ -> () -> {});
        assertThrows(ReloadGraph.CycleException.class, () -> ReloadGraph.planLayers(List.of(a, b)));

        ReloadReport report = ReloadGraph.execute(
                List.of(a, b),
                new ResourceScope(err -> { throw new AssertionError(err); }),
                Runnable::run,
                new Object(),
                () -> false,
                "closed",
                err -> { throw new AssertionError(err); },
                null
        );
        ReloadReport.Failure failure = assertInstanceOf(ReloadReport.Failure.class, report);
        assertEquals("plan", failure.phase());
        assertTrue(failure.errors().getFirst().contains("cycle"));
    }

    @Test
    void preparesIndependentSameLayerStagesInParallelAndCommitsInOrder() {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch bothEntered = new CountDownLatch(2);
            List<String> events = Collections.synchronizedList(new ArrayList<>());

            Reloadable core = participant("core", StageId.CORE_CONFIG, Set.of(), _ -> {
                events.add("prepare:core");
                return () -> events.add("commit:core");
            });
            Reloadable locale = participant("locale", StageId.LOCALE, Set.of(StageId.CORE_CONFIG), _ -> {
                bothEntered.countDown();
                if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("locale did not run in parallel with registries");
                }
                return () -> events.add("commit:locale");
            });
            Reloadable reg = participant("reg", StageId.REGISTRIES, Set.of(StageId.CORE_CONFIG), _ -> {
                bothEntered.countDown();
                if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("reg did not run in parallel with locale");
                }
                return () -> events.add("commit:reg");
            });
            Reloadable views = participant("views", StageId.VIEWS, Set.of(StageId.LOCALE, StageId.REGISTRIES), _ -> {
                events.add("prepare:views");
                return () -> events.add("commit:views");
            });

            List<List<Reloadable>> layers = ReloadGraph.planLayers(List.of(views, reg, locale, core));
            assertEquals(3, layers.size());
            assertEquals(1, layers.get(0).size());
            assertEquals(2, layers.get(1).size());
            assertEquals(1, layers.get(2).size());

            try (ResourceScope scope = new ResourceScope(err -> { throw new AssertionError(err); })) {
                ReloadReport report = ReloadGraph.execute(
                        List.of(views, reg, locale, core), scope, pool, new Object(), () -> false, "closed",
                        err -> { throw new AssertionError(err); }, null
                );
                ReloadReport.Success ok = assertInstanceOf(ReloadReport.Success.class, report);
                assertEquals(4, ok.reloadedCount());
                assertTrue(events.indexOf("commit:core") < events.indexOf("commit:locale"));
                assertTrue(events.indexOf("commit:core") < events.indexOf("commit:reg"));
                assertTrue(events.indexOf("commit:locale") < events.indexOf("commit:views"));
                assertTrue(events.indexOf("commit:reg") < events.indexOf("commit:views"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void abortsPreparedInReverseOrderAndManagesRevisionScopes() {
        List<String> log = new ArrayList<>();
        AtomicBoolean shouldFail = new AtomicBoolean(true);
        AtomicInteger rev = new AtomicInteger();

        try (ComponentContainer root = ComponentContainer.root("host", err -> { throw new AssertionError(err); })) {
            ResourceScope initial = root.activeRevisionScope();
            root.registerReloadable(participant("s1", StageId.CORE_CONFIG, Set.of(), next -> {
                int r = rev.incrementAndGet();
                next.onClose(() -> log.add("close-rev-" + r + "-s1"));
                return new Reloadable.Prepared() {
                    @Override public void commit() { log.add("commit:s1"); }
                    @Override public void abort() { log.add("abort:s1"); }
                };
            }));
            root.registerReloadable(participant("s2", StageId.LOCALE, Set.of(StageId.CORE_CONFIG), next -> {
                int r = rev.get();
                next.onClose(() -> log.add("close-rev-" + r + "-s2"));
                return new Reloadable.Prepared() {
                    @Override public void commit() { log.add("commit:s2"); }
                    @Override public void abort() { log.add("abort:s2"); }
                };
            }));
            root.registerReloadable(participant("s3", StageId.VIEWS, Set.of(StageId.LOCALE), _ -> {
                if (shouldFail.get()) throw new IllegalStateException("boom");
                return () -> log.add("commit:s3");
            }));

            assertInstanceOf(ReloadReport.Failure.class, root.reloadAll());
            assertEquals(List.of("abort:s2", "abort:s1", "close-rev-1-s2", "close-rev-1-s1"), log);
            assertFalse(initial.isClosed());
            assertSame(initial, root.activeRevisionScope());

            log.clear();
            shouldFail.set(false);
            assertInstanceOf(ReloadReport.Success.class, root.reloadAll());
            assertTrue(initial.isClosed());
            assertFalse(root.activeRevisionScope().isClosed());
            assertEquals(List.of("commit:s1", "commit:s2", "commit:s3"), log);
        }
        assertTrue(log.contains("close-rev-2-s1"));
    }

    @Test
    void cascadesHostBeforeChildrenAndSharesReloadLock() {
        List<String> order = new ArrayList<>();
        AtomicInteger childCount = new AtomicInteger();

        try (ComponentContainer root = ComponentContainer.root("host", err -> { throw new AssertionError(err); })) {
            root.registerReloadable(participant("host", StageId.CORE_CONFIG, Set.of(), _ -> () -> order.add("host")));
            ComponentContainer alpha = root.createChild("Alpha", err -> { throw new AssertionError(err); });
            alpha.registerReloadable(participant("alpha", StageId.DOMAIN_CONTENT, Set.of(), _ -> () -> {
                childCount.incrementAndGet();
                order.add("alpha");
            }));
            assertEquals(alpha, root.findChild("alpha"));
            assertSame(root.reloadLock(), alpha.reloadLock());

            root.reloadLock().lock();
            try {
                assertFalse(CompletableFuture.supplyAsync(() -> alpha.reloadLock().tryLock()).join());
                assertThrows(IllegalStateException.class, root::reloadAll);
            } finally {
                root.reloadLock().unlock();
            }

            ReloadReport.Success ok = assertInstanceOf(ReloadReport.Success.class, root.reloadCascadeAsync(Runnable::run).join());
            assertEquals(2, ok.reloadedCount());
            assertEquals(List.of("host", "alpha"), order);
            assertEquals(1, childCount.get());

            ReloadReport.Failure missing = assertInstanceOf(
                    ReloadReport.Failure.class,
                    root.reloadPluginAsync("Missing", Runnable::run).join()
            );
            assertEquals("missing-plugin", missing.phase());

            alpha.close();
            assertNull(root.findChild("Alpha"));
        }
    }

    @Test
    void saturatedDiskLaneCompletesEveryConcurrentReload() throws Exception {
        var commits = new AtomicInteger();
        var barrier = new java.util.concurrent.CyclicBarrier(16);
        var submitted = new AtomicInteger();
        try (var disk = new com.aether.core.exec.BackgroundIoExecutor("saturated", 16);
             var root = ComponentContainer.root("host", ex -> { throw new AssertionError(ex); })) {
            for (String name : List.of("config", "lang")) {
                root.registerReloadable(participant(name, StageId.CORE_CONFIG, Set.of(), scope -> commits::incrementAndGet));
            }
            var calls = new ArrayList<CompletableFuture<ReloadReport>>();
            for (int i = 0; i < 16; i++) {
                calls.add(root.reloadCascadeAsync(job -> disk.execute(() -> {
                    if (submitted.getAndIncrement() < 16) {
                        try {
                            barrier.await(5, TimeUnit.SECONDS);
                        } catch (Exception ex) {
                            throw new AssertionError(ex);
                        }
                    }
                    job.run();
                })));
            }
            for (var call : calls) assertInstanceOf(ReloadReport.Success.class, call.get(10, TimeUnit.SECONDS));
            assertEquals(32, commits.get());
        }
    }

    @Test
    void registrationsOwnIndependentLifetimesAndCannotCommitAfterWithdrawal() {
        var count = new AtomicInteger();
        try (var root = ComponentContainer.root("host", ex -> { throw new AssertionError(ex); })) {
            var item = participant("shared", StageId.CORE_CONFIG, Set.of(), scope -> count::incrementAndGet);
            var a = root.registerReloadable(item);
            var b = root.registerReloadable(item);
            assertInstanceOf(ReloadReport.Success.class, root.reloadAll());
            a.close();
            assertInstanceOf(ReloadReport.Success.class, root.reloadAll());
            assertEquals(2, count.get());
            root.registerReloadable(participant("release", StageId.VIEWS, Set.of(StageId.CORE_CONFIG), scope -> {
                b.close();
                return count::incrementAndGet;
            }));
            assertInstanceOf(ReloadReport.Failure.class, root.reloadAll());
            assertEquals(2, count.get());
        }
    }

    @Test
    void cleanupContinuesAfterFatalRollback() {
        var log = new ArrayList<String>();
        try (var root = ComponentContainer.root("host", ex -> log.add("reported"))) {
            root.registerReloadable(participant("a", StageId.CORE_CONFIG, Set.of(), scope -> new Reloadable.Prepared() {
                @Override public void commit() {}
                @Override public void rollback() { log.add("undo:a"); }
                @Override public void abort() { log.add("abort:a"); }
            }));
            root.registerReloadable(participant("b", StageId.VIEWS, Set.of(StageId.CORE_CONFIG), scope -> new Reloadable.Prepared() {
                @Override public void commit() { throw new IllegalStateException("commit"); }
                @Override public void rollback() { throw new AssertionError("undo:b"); }
                @Override public void abort() { log.add("abort:b"); }
            }));
            assertThrows(AssertionError.class, root::reloadAll);
            assertEquals(List.of("undo:a", "abort:b", "abort:a"), log);
        }
    }

    @Test
    void singleWorkerAndFailedChildCommitRestoreThePreviousRevision() throws Exception {
        var state = new AtomicInteger();
        var attempts = new AtomicInteger();
        var failures = new ArrayList<Throwable>();
        try (var pool = Executors.newSingleThreadExecutor();
             var root = ComponentContainer.root("host", failures::add)) {
            var child = root.createChild("child", failures::add);
            var shared = participant("shared", StageId.CORE_CONFIG, Set.of(), scope -> new Reloadable.Prepared() {
                @Override public void commit() { state.incrementAndGet(); attempts.incrementAndGet(); }
                @Override public void rollback() { state.decrementAndGet(); }
            });
            root.registerReloadable(shared);
            child.registerReloadable(shared);
            root.registerReloadable(participant("peer", StageId.CORE_CONFIG, Set.of(), scope -> () -> {}));
            child.registerReloadable(participant("failure", StageId.DOMAIN_CONTENT, Set.of(),
                    scope -> () -> { throw new IllegalStateException("fail"); }));
            child.registerReloadable(participant("late", StageId.DOMAIN_CONTENT, Set.of(), scope -> state::incrementAndGet));
            var previous = root.activeRevisionScope();
            var report = root.reloadCascadeAsync(pool).get(5, TimeUnit.SECONDS);
            assertEquals("commit", assertInstanceOf(ReloadReport.Failure.class, report).phase());
            assertEquals(0, state.get());
            assertEquals(1, attempts.get());
            assertEquals(1, failures.size());
            assertSame(previous, root.activeRevisionScope());
        }
    }

    @FunctionalInterface
    private interface PrepareFn {
        Reloadable.Prepared apply(ResourceScope scope) throws Exception;
    }

    private static Reloadable participant(String name, StageId stage, Set<StageId> deps, PrepareFn fn) {
        return new Reloadable() {
            @Override public String reloadName() { return name; }
            @Override public StageId stage() { return stage; }
            @Override public Set<StageId> dependsOn() { return deps; }
            @Override public Prepared prepareReload(ResourceScope nextScope) throws Exception { return fn.apply(nextScope); }
        };
    }
}
