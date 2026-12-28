package com.aether.engine.internal;

import com.aether.core.spatial.PackedPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

final class ChunkBucketGridTest {
    private final ChunkBucketGrid<String> grid = new ChunkBucketGrid<>();
    private final UUID world = UUID.randomUUID();
    private final long origin = PackedPos.packChunk(-1, 2);

    @Test
    void queuedReadersObserveDrainingButNeverReuseARetiredBucket() {
        long destination = PackedPos.packChunk(0, 2);
        grid.add(world, origin, "a");
        var seen = grid.bucketSet(world, origin);
        grid.relocate(world, origin, origin, "a");
        assertSame(seen, grid.bucketSet(world, origin));
        grid.add(world, origin, "b");
        assertEquals(Set.of("a", "b"), seen);
        grid.relocate(world, origin, destination, "a");
        assertEquals(Set.of("b"), seen);
        assertEquals(Set.of("a"), grid.bucketSet(world, destination));
        grid.remove(world, origin, "b");
        assertNull(grid.bucketSet(world, origin));
        grid.add(world, origin, "c");
        assertTrue(seen.isEmpty());
        assertEquals(Set.of("c"), grid.bucketSet(world, origin));
        grid.removeWorld(world);
        assertNull(grid.world(world));
    }

    @Test
    void racingLastRemovalsCannotOrphanNewMembers() throws Exception {
        Set<String> names = Set.of("a", "b", "c", "d");
        var start = new CountDownLatch(1);
        var tasks = new ArrayList<Future<?>>();
        try (var pool = Executors.newFixedThreadPool(names.size())) {
            for (String name : names) {
                tasks.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 2_000; i++) {
                        grid.add(world, origin, name);
                        assertTrue(grid.bucketSet(world, origin).contains(name));
                        grid.remove(world, origin, name);
                    }
                    grid.add(world, origin, name);
                    return null;
                }));
            }
            start.countDown();
            for (var task : tasks) task.get();
        }
        assertEquals(names, grid.bucketSet(world, origin));
        for (String name : names) grid.remove(world, origin, name);
        assertTrue(grid.world(world).isEmpty());
    }
}
