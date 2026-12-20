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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
             PlayerDataStore<Profile> store = new PlayerDataStore<>(codec, io, ex -> error.compareAndSet(null, ex))) {

            // 1. Pre-login preload loads default for brand-new player into L1 hot storage
            Profile preloaded = store.preloadPlayer(alice, "Alice");
            assertEquals(new Profile("Alice", 0), preloaded);
            assertEquals(1, dbLoads.get());
            assertTrue(store.isOnlineLoaded(alice));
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
            assertFalse(store.isOnlineLoaded(alice));
            assertNull(store.getOnline(alice));
            assertEquals(50, store.getCached(alice).xp());

            Profile reconnected = store.preloadPlayer(alice, "Alice");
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
             PlayerDataStore<Profile> store = new PlayerDataStore<>(codec, io, ex -> error.compareAndSet(null, ex));
             ExecutorService pool = Executors.newFixedThreadPool(8)) {

            store.preloadPlayer(player, "StressUser");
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
             PlayerDataStore<Profile> store = new PlayerDataStore<>(codec, io, ex -> {
                 throw new AssertionError(ex);
             })) {

            // 1. Mid-login disconnect while codec.load is in flight must NEVER leak into online map
            var preloadFuture = io.supply(() -> store.preloadPlayer(dropper, "Dropper"));
            assertTrue(loadStarted.await(3, TimeUnit.SECONDS));
            store.releasePlayer(dropper);
            allowLoadFinish.countDown();
            preloadFuture.get(3, TimeUnit.SECONDS);

            assertFalse(store.isOnlineLoaded(dropper));
            assertNull(store.getOnline(dropper));
            assertNotNull(store.getCached(dropper));

            // 2. Releasing a dirty online player automatically triggers async persistence flush
            store.preloadPlayer(quitter, "Quitter");
            store.mutateLoaded(quitter, p -> p.addXp(99));
            store.releasePlayer(quitter);
            assertTrue(autoFlushed.await(3, TimeUnit.SECONDS));
            assertEquals(100, db.get(quitter).xp());
        }
    }
}
