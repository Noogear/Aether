package com.aether.core.kernel;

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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ReloadGraphTest {

    @Test
    void detectsStageCyclesAndThrowsCycleException() {
        Reloadable a = participant("a", StageId.LOCALE, Set.of(StageId.VIEWS), _ -> () -> {});
        Reloadable b = participant("b", StageId.VIEWS, Set.of(StageId.LOCALE), _ -> () -> {});
        assertThrows(ReloadGraph.CycleException.class, () -> ReloadGraph.planLayers(List.of(a, b)));

        ReloadReport report = ReloadGraph.execute(
                List.of(a, b),
                new RevisionScope(1L, err -> { throw new AssertionError(err); }),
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

            RevisionScope scope = new RevisionScope(1L, err -> { throw new AssertionError(err); });
            ReloadReport report = ReloadGraph.execute(
                    List.of(views, reg, locale, core), scope, pool, new Object(), () -> false, "closed",
                    err -> { throw new AssertionError(err); }, null
            );
            ReloadReport.Success ok = assertInstanceOf(ReloadReport.Success.class, report);
            assertEquals(4, ok.reloadedCount());
            assertEquals("commit:core", events.get(events.indexOf("commit:core")));
            assertTrue(events.indexOf("commit:core") < events.indexOf("commit:locale"));
            assertTrue(events.indexOf("commit:core") < events.indexOf("commit:reg"));
            assertTrue(events.indexOf("commit:locale") < events.indexOf("commit:views"));
            assertTrue(events.indexOf("commit:reg") < events.indexOf("commit:views"));
            scope.close();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void abortsPreparedInReverseOrderAndManagesRevisionScopes() {
        List<String> log = new ArrayList<>();
        AtomicBoolean shouldFail = new AtomicBoolean(true);

        try (ComponentContainer root = ComponentContainer.root("host", err -> { throw new AssertionError(err); })) {
            RevisionScope initial = root.activeRevision();
            root.registerReloadable(participant("s1", StageId.CORE_CONFIG, Set.of(), next -> {
                next.onClose(() -> log.add("close-rev-" + next.revision() + "-s1"));
                return new Reloadable.Prepared() {
                    @Override public void commit() { log.add("commit:s1"); }
                    @Override public void abort() { log.add("abort:s1"); }
                };
            }));
            root.registerReloadable(participant("s2", StageId.LOCALE, Set.of(StageId.CORE_CONFIG), next -> {
                next.onClose(() -> log.add("close-rev-" + next.revision() + "-s2"));
                return new Reloadable.Prepared() {
                    @Override public void commit() { log.add("commit:s2"); }
                    @Override public void abort() { log.add("abort:s2"); }
                };
            }));
            root.registerReloadable(participant("s3", StageId.VIEWS, Set.of(StageId.LOCALE), next -> {
                if (shouldFail.get()) {
                    throw new IllegalStateException("boom");
                }
                return () -> log.add("commit:s3");
            }));

            ReloadReport failed = root.reloadAll();
            assertInstanceOf(ReloadReport.Failure.class, failed);
            assertEquals(List.of("abort:s2", "abort:s1", "close-rev-1-s2", "close-rev-1-s1"), log);
            assertFalse(initial.isClosed());
            assertEquals(0L, root.activeRevision().revision());

            log.clear();
            shouldFail.set(false);
            ReloadReport ok = root.reloadAll();
            assertInstanceOf(ReloadReport.Success.class, ok);
            assertTrue(initial.isClosed());
            assertEquals(2L, root.activeRevision().revision());
            assertEquals(List.of("commit:s1", "commit:s2", "commit:s3"), log);
        }
        assertTrue(log.contains("close-rev-2-s1"));
    }

    @Test
    void cascadesHostBeforeChildrenAndEnforcesOperationLease() {
        List<String> order = new ArrayList<>();
        AtomicInteger childCount = new AtomicInteger();

        try (ComponentContainer root = ComponentContainer.root("host", err -> { throw new AssertionError(err); })) {
            root.registerReloadable(participant("host", StageId.CORE_CONFIG, Set.of(), _ -> () -> order.add("host")));
            ComponentContainer alpha = root.createChild("Alpha", err -> { throw new AssertionError(err); });
            alpha.registerReloadable(participant("alpha", StageId.DOMAIN_CONTENT, Set.of(), _ -> () -> {
                childCount.incrementAndGet();
                order.add("alpha");
            }));
            assertSameContainer(alpha, root.findChild("alpha"));

            OperationLease.Permit permit = root.operationLease().tryAcquire("maintenance");
            assertTrue(root.operationLease().isHeld());
            assertEquals("maintenance", root.operationLease().activeOperation());
            assertNull(alpha.operationLease().tryAcquire("concurrent"));
            assertNull(CompletableFuture.supplyAsync(() -> alpha.operationLease().tryAcquire("cross-thread")).join());
            assertThrows(IllegalStateException.class, () -> root.operationLease().acquire("reentrant"));
            permit.close();
            permit.close();
            assertFalse(root.operationLease().isHeld());

            ReloadReport cascade = root.reloadCascadeAsync(Runnable::run).join();
            ReloadReport.Success ok = assertInstanceOf(ReloadReport.Success.class, cascade);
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

    private static void assertSameContainer(ComponentContainer expected, ComponentContainer actual) {
        assertEquals(expected, actual);
    }

    @FunctionalInterface
    private interface PrepareFn {
        Reloadable.Prepared apply(RevisionScope scope) throws Exception;
    }

    private static Reloadable participant(String name, StageId stage, Set<StageId> deps, PrepareFn fn) {
        return new Reloadable() {
            @Override public String reloadName() { return name; }
            @Override public StageId stage() { return stage; }
            @Override public Set<StageId> dependsOn() { return deps; }
            @Override public Prepared prepareReload(RevisionScope nextScope) throws Exception { return fn.apply(nextScope); }
        };
    }
}
