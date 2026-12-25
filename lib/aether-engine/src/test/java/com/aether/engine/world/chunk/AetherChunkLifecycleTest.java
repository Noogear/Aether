package com.aether.engine.world.chunk;

import com.aether.core.kernel.ResourceScope;
import com.aether.core.spatial.PackedPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ChunkKeyRegistry}, {@link AetherChunk}, {@link AetherWorld}, and {@link AetherWorldManager}
 * lifecycle transitions, persistence flags, scope teardown, and concurrent slot growth.
 */
final class AetherChunkLifecycleTest {

    @Test
    void lifecycleCallbacksFireInOrderAndHonorPersistAcrossUnload() {
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        UUID worldId = UUID.randomUUID();
        long chunkKey = PackedPos.packChunk(3, -4);

        try (AetherWorldManager manager = AetherWorldManager.forStandalone()) {
            ChunkKey<String> volatileKey = manager.keys().register(
                    "test:volatile",
                    () -> "v",
                    v -> events.add("act:" + v),
                    v -> events.add("deact:" + v),
                    v -> events.add("unload:" + v),
                    false
            );
            ChunkKey<String> persistKey = manager.keys().register(
                    "test:persist",
                    () -> "p",
                    v -> events.add("act:" + v),
                    v -> events.add("deact:" + v),
                    v -> events.add("unload:" + v),
                    true
            );
            assertThrows(IllegalStateException.class, () ->
                    manager.keys().register("test:volatile", null, null, null, null));

            AetherWorld world = manager.world(worldId);
            AetherChunk chunk = world.getOrCreateChunk(chunkKey);
            assertFalse(chunk.isActivated());
            assertEquals("v", chunk.getOrCreate(volatileKey));
            assertEquals("p", chunk.getOrCreate(persistKey));
            assertSame(chunk, manager.findChunkAtBlock(worldId, (3 << 4) + 5, (-4 << 4) + 9));

            manager.onChunkLoad(worldId, chunkKey);
            assertTrue(chunk.isActivated());
            assertEquals(List.of("act:v", "act:p"), events);

            events.clear();
            manager.onChunkUnload(worldId, chunkKey);
            assertFalse(chunk.isActivated());
            assertFalse(chunk.isUnloaded());
            assertNull(chunk.get(volatileKey));
            assertEquals("p", chunk.get(persistKey));
            assertEquals(List.of("deact:v", "deact:p", "unload:v"), events);
            assertEquals(1, world.chunkCount());

            events.clear();
            manager.unloadWorld(worldId);
            assertTrue(chunk.isUnloaded());
            assertEquals(List.of("unload:p"), events);
            assertNull(manager.findWorld(worldId));
        }
    }

    @Test
    void emptyNonPersistentChunkRetiresOnUnloadAndScopeUnregistersKey() {
        UUID worldId = UUID.randomUUID();
        long chunkKey = PackedPos.packChunk(1, 2);
        AtomicInteger unloaded = new AtomicInteger();

        try (AetherWorldManager manager = AetherWorldManager.forStandalone();
             ResourceScope scope = new ResourceScope(err -> { throw new AssertionError(err); })) {
            ChunkKey<String> scoped = manager.keys().register(
                    "test:scoped", () -> "data", null, null, v -> unloaded.incrementAndGet(), true, scope
            );
            AetherChunk chunk = manager.world(worldId).getOrCreateChunk(chunkKey);
            chunk.getOrCreate(scoped);
            scope.close();
            assertEquals(1, unloaded.get());
            assertNull(chunk.get(scoped));
            assertEquals(0, manager.world(worldId).chunkCount());

            ChunkKey<String> ephemeral = manager.keys().register(
                    "test:ephemeral", () -> "tmp", null, null, v -> unloaded.incrementAndGet(), false
            );
            AetherChunk c2 = manager.world(worldId).getOrCreateChunk(chunkKey);
            c2.getOrCreate(ephemeral);
            manager.onChunkLoad(worldId, chunkKey);
            manager.onChunkUnload(worldId, chunkKey);
            assertTrue(c2.isUnloaded());
            assertEquals(2, unloaded.get());
            assertEquals(0, manager.world(worldId).chunkCount());
            assertThrows(IllegalStateException.class, () -> c2.set(ephemeral, "late"));
        }
    }

    @Test
    void concurrentSlotGrowthAndChunkChurnRemainThreadSafe() throws Exception {
        UUID worldId = UUID.randomUUID();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        try (AetherWorldManager manager = AetherWorldManager.forStandalone();
             ExecutorService pool = Executors.newFixedThreadPool(6)) {
            List<ChunkKey<AtomicInteger>> keys = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                keys.add(manager.keys().register("test:slot_" + i, AtomicInteger::new, null, null, null, true));
            }
            CountDownLatch done = new CountDownLatch(6);
            for (int t = 0; t < 6; t++) {
                int worker = t;
                pool.submit(() -> {
                    try {
                        for (int i = 0; i < 200; i++) {
                            long ck = PackedPos.packChunk((worker + i) % 8, i % 4);
                            AetherChunk chunk = manager.world(worldId).getOrCreateChunk(ck);
                            ChunkKey<AtomicInteger> k = keys.get(i % keys.size());
                            chunk.getOrCreate(k).incrementAndGet();
                            assertNotNull(chunk.get(k));
                        }
                    } catch (Throwable ex) {
                        failure.compareAndSet(null, ex);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(10, TimeUnit.SECONDS));
            assertNull(failure.get());
            int total = 0;
            AetherWorld world = manager.world(worldId);
            AtomicInteger sum = new AtomicInteger();
            world.forEachChunk(ch -> {
                for (ChunkKey<AtomicInteger> k : keys) {
                    AtomicInteger counter = ch.get(k);
                    if (counter != null) {
                        sum.addAndGet(counter.get());
                    }
                }
            });
            total = sum.get();
            assertEquals(1200, total);
        }
    }
}
