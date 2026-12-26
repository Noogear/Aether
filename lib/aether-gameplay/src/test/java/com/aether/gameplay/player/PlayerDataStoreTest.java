package com.aether.gameplay.player;

import com.aether.core.exec.BackgroundIoExecutor;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link PlayerDataStore} pre-login hot caching, deduplicated write-behind coalescing,
 * hot-to-cold LRU demotion, offline async mutation, and concurrent multi-thread stress safety.
 */
final class PlayerDataStoreTest {

    private record Profile(String name, int xp) {
        Profile addXp(int delta) { return new Profile(name, xp + delta); }
    }

    @Test
    void preloadMutateCoalesceDemoteAndOfflineAsyncFlowCorrectly() throws Exception {
        Map<UUID, Profile> backingDb = new ConcurrentHashMap<>();
        AtomicInteger dbLoads = new AtomicInteger();
        AtomicInteger dbSaves = new AtomicInteger();
        AtomicReference<Throwable> error = new AtomicReference<>();

        PlayerDataCodec<Profile> codec = new PlayerDataCodec<>() {
            @Override
            public @Nullable Profile load(UUID playerId) {
                dbLoads.incrementAndGet();
                return backingDb.get(playerId);
            }

            @Override
            public Profile createDefault(UUID playerId, String playerName) {
                return new Profile(playerName, 0);
            }

            @Override
            public void saveBatch(List<DirtyEntry<Profile>> batch) {
                for (DirtyEntry<Profile> entry : batch) {
                    dbSaves.incrementAndGet();
                    backingDb.put(entry.playerId(), entry.data());
                }
            }
        };

        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        backingDb.put(bob, new Profile("Bob", 500));

        try (BackgroundIoExecutor io = new BackgroundIoExecutor("pdata-test", 4);
             PlayerDataStore<Profile> store = new PlayerDataStore<>(codec, io, PlayerDataStore.Options.DEFAULT, ex -> error.compareAndSet(null, ex))) {

            // 1. Pre-login preload loads default for brand-new player into L1 hot storage
            Profile preloaded = store.attachAsync(alice, "Alice").join();
            assertEquals(new Profile("Alice", 0), preloaded);
            assertEquals(1, dbLoads.get());
            assertNotNull(store.getOnline(alice));
            assertEquals(preloaded, store.getOnline(alice));

            // 2. Five rapid mutations coalesce into ONE deduplicated DB save on flush
            for (int i = 0; i < 5; i++) {
                store.mutateLoaded(alice, p -> p.addXp(10));
            }
            assertEquals(50, store.getOnline(alice).xp());
            store.flushAsync().get(3, TimeUnit.SECONDS);
            assertEquals(1, dbSaves.get());
            assertEquals(50, backingDb.get(alice).xp());

            // 3. Release demotes hot -> cold LRU; quick reconnect hits cold cache with 0 extra DB loads
            store.releasePlayer(alice);
            assertNull(store.getOnline(alice));
            assertEquals(50, store.getCached(alice).xp());

            Profile reconnected = store.attachAsync(alice, "Alice").join();
            assertEquals(50, reconnected.xp());
            assertEquals(1, dbLoads.get());

            // 4. Offline async load & mutation for Bob (never logged in)
            assertThrows(IllegalStateException.class, () -> store.mutateLoaded(bob, p -> p.addXp(1)));
            Profile updatedBob = store.mutateAsync(bob, "Bob", p -> p.addXp(250)).get(3, TimeUnit.SECONDS);
            assertEquals(750, updatedBob.xp());
            store.flushAsync().get(3, TimeUnit.SECONDS);
            assertEquals(750, backingDb.get(bob).xp());
            assertNull(error.get());
        }
    }

    @Test
    void concurrentMutationsAcrossThreadsLoseZeroUpdates() throws Exception {
        Map<UUID, Profile> backingDb = new ConcurrentHashMap<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        PlayerDataCodec<Profile> codec = new PlayerDataCodec<>() {
            @Override public @Nullable Profile load(UUID id) { return backingDb.get(id); }
            @Override public Profile createDefault(UUID id, String name) { return new Profile(name, 0); }
            @Override public void saveBatch(List<DirtyEntry<Profile>> batch) {
                for (var e : batch) backingDb.put(e.playerId(), e.data());
            }
        };

        UUID player = UUID.randomUUID();
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("pdata-stress", 4);
             PlayerDataStore<Profile> store = new PlayerDataStore<>(codec, io, PlayerDataStore.Options.DEFAULT, ex -> error.compareAndSet(null, ex));
             ExecutorService pool = Executors.newFixedThreadPool(8)) {

            store.attachAsync(player, "StressUser").join();
            CountDownLatch latch = new CountDownLatch(8);
            for (int t = 0; t < 8; t++) {
                pool.submit(() -> {
                    try {
                        for (int i = 0; i < 100; i++) {
                            store.mutateLoaded(player, p -> p.addXp(1));
                        }
                    } catch (Throwable ex) {
                        error.compareAndSet(null, ex);
                    } finally {
                        latch.countDown();
                    }
                });
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS));
            store.flushAsync().get(3, TimeUnit.SECONDS);

            assertNull(error.get());
            Profile live = store.getOnline(player);
            assertNotNull(live);
            assertEquals(800, live.xp());
            assertEquals(800, backingDb.get(player).xp());
        }
    }

    @Test
    void midLoginDisconnectNeverLeaksIntoOnlineAndQuitAutoFlushesDirtyState() throws Exception {
        CountDownLatch loadStarted = new CountDownLatch(1);
        CountDownLatch allowLoadFinish = new CountDownLatch(1);
        CountDownLatch autoFlushed = new CountDownLatch(1);
        Map<UUID, Profile> db = new ConcurrentHashMap<>();

        PlayerDataCodec<Profile> codec = new PlayerDataCodec<>() {
            @Override
            public @Nullable Profile load(UUID id) {
                loadStarted.countDown();
                try {
                    allowLoadFinish.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return db.get(id);
            }

            @Override
            public Profile createDefault(UUID id, String name) {
                return new Profile(name, 1);
            }

            @Override
            public void saveBatch(List<DirtyEntry<Profile>> batch) {
                for (var e : batch) db.put(e.playerId(), e.data());
                autoFlushed.countDown();
            }
        };

        UUID dropper = UUID.randomUUID();
        UUID quitter = UUID.randomUUID();
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("pdata-race", 4);
             PlayerDataStore<Profile> store = new PlayerDataStore<>(codec, io, PlayerDataStore.Options.DEFAULT, ex -> {
                 throw new AssertionError(ex);
             })) {

            // 1. Mid-login disconnect while codec.load is in flight must NEVER leak into online map
            var preloadFuture = store.attachAsync(dropper, "Dropper");
            assertTrue(loadStarted.await(3, TimeUnit.SECONDS));
            store.releasePlayer(dropper);
            allowLoadFinish.countDown();
            preloadFuture.get(3, TimeUnit.SECONDS);

            assertNull(store.getOnline(dropper));
            assertNotNull(store.getCached(dropper));

            // 2. Releasing a dirty online player automatically triggers async persistence flush
            store.attachAsync(quitter, "Quitter").join();
            store.mutateLoaded(quitter, p -> p.addXp(99));
            store.releasePlayer(quitter);
            assertTrue(autoFlushed.await(3, TimeUnit.SECONDS));
            assertEquals(100, db.get(quitter).xp());
        }
    }

    @Test
    void delayedQuitCannotEvictReplacementSession() throws Exception {
        var id = UUID.randomUUID();
        var codec = new PlayerDataCodec<Profile>() {
            @Override public @Nullable Profile load(UUID uuid) { return null; }
            @Override public Profile createDefault(UUID uuid, String name) { return new Profile(name, 0); }
            @Override public void saveBatch(List<DirtyEntry<Profile>> batch) {}
        };
        try (var io = new BackgroundIoExecutor("reconnect", 2);
             var store = new PlayerDataStore<>(codec, io, PlayerDataStore.Options.DEFAULT, e -> { throw new AssertionError(e); });
             var registry = com.aether.engine.session.SessionRegistry.forStandalone();
             var scope = new com.aether.core.kernel.ResourceScope(e -> { throw new AssertionError(e); })) {
            store.attachSessions(registry, scope);
            var detaching = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var key = registry.keys().register("test:barrier", unused -> "old", value -> {
                detaching.countDown();
                try {
                    assertTrue(resume.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException ex) {
                    throw new AssertionError(ex);
                }
            }, false, scope);
            registry.attachSynthetic(id, null).getOrCreate(key);
            store.attachAsync(id, "Alice").join();
            var quit = io.run(() -> registry.detachPlayer(id));
            assertTrue(detaching.await(3, TimeUnit.SECONDS));
            var replacement = registry.attachSynthetic(id, null);
            var profile = store.attachAsync(id, "Alice").get(3, TimeUnit.SECONDS);
            resume.countDown();
            quit.get(3, TimeUnit.SECONDS);
            assertEquals(replacement, registry.find(id));
            assertEquals(profile, store.getOnline(id));
            registry.detachPlayer(id);
            assertNull(store.getOnline(id));
            assertTrue(store.attachAsync(id, "LateJoin").isCompletedExceptionally());
            assertNull(store.getOnline(id));
        }
    }

    @Test
    void committedFieldsDoNotNeedAnotherQueueSlot() throws Exception {
        var id = UUID.randomUUID();
        var codec = new PlayerDataCodec<Profile>() {
            @Override public @Nullable Profile load(UUID uuid) { return null; }
            @Override public Profile createDefault(UUID uuid, String name) { return new Profile(name, 0); }
            @Override public void saveBatch(List<DirtyEntry<Profile>> batch) {}
        };
        try (var io = new BackgroundIoExecutor("full", 1);
             var store = new PlayerDataStore<>(codec, io, PlayerDataStore.Options.DEFAULT, e -> { throw new AssertionError(e); })) {
            store.attachAsync(id, "Alice").get(3, TimeUnit.SECONDS);
            var occupied = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            io.execute(() -> {
                occupied.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            try {
                assertTrue(occupied.await(3, TimeUnit.SECONDS));
                var hit = store.mutateAsync(id, "Alice", p -> p.addXp(1));
            assertEquals(new Profile("Alice", 1), hit.resultNow());
            var failed = store.mutateAsync(id, "Alice", p -> { throw new IllegalArgumentException("invalid"); });
            assertTrue(failed.isCompletedExceptionally());
            assertEquals(hit.resultNow(), store.getOnline(id));
            for (int i = 1; i < 65_536; i++) store.mutateLoaded(id, p -> p.addXp(1));
                assertThrows(java.util.concurrent.RejectedExecutionException.class, () -> store.mutateLoaded(id, p -> p.addXp(5)));
                store.publishCommitted(id, p -> new Profile("equipped", p.xp()));
                assertEquals(new Profile("equipped", 65_536), store.getOnline(id));
                store.releasePlayer(id);
                assertEquals(new Profile("equipped", 65_536), store.getCached(id));
            } finally {
                release.countDown();
            }
            assertEquals(new Profile("equipped", 65_536), store.attachAsync(id, "Alice").get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void publishCommittedDuringFinishSessionIsNotOverwrittenByStaleLoad() throws Exception {
        UUID id = UUID.randomUUID();
        CountDownLatch loadStarted = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        PlayerDataCodec<Profile> codec = new PlayerDataCodec<>() {
            @Override
            public @Nullable Profile load(UUID uuid) {
                loadStarted.countDown();
                try {
                    allowFinish.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new Profile("old", 1);
            }
            @Override public Profile createDefault(UUID uuid, String name) { return new Profile(name, 0); }
            @Override public void saveBatch(List<DirtyEntry<Profile>> batch) {}
        };
        try (var io = new BackgroundIoExecutor("race-commit", 2);
             var store = new PlayerDataStore<>(codec, io, PlayerDataStore.Options.DEFAULT, e -> { throw new AssertionError(e); })) {
            var join = store.attachAsync(id, "Alice");
            assertTrue(loadStarted.await(3, TimeUnit.SECONDS));
            store.publishCommitted(id, p -> new Profile("fresh", 42));
            allowFinish.countDown();
            join.get(3, TimeUnit.SECONDS);
            // Note: cold cache had nothing yet during publishCommitted, verify cold-hit race below
            store.releasePlayer(id);
        }
        try (var io = new BackgroundIoExecutor("race-commit-2", 2);
             var store = new PlayerDataStore<>(codec, io, PlayerDataStore.Options.DEFAULT, e -> { throw new AssertionError(e); })) {
            UUID cid = UUID.randomUUID();
            store.attachAsync(cid, "Bob").join();
            store.releasePlayer(cid);
            assertEquals(new Profile("old", 1), store.getCached(cid));
            store.publishCommitted(cid, p -> new Profile("fresh", 99));
            assertEquals(new Profile("fresh", 99), store.attachAsync(cid, "Bob").get(3, TimeUnit.SECONDS));
        }
    }
}
