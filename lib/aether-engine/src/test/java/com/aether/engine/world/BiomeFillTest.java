package com.aether.engine.world;

import com.aether.core.spatial.PackedPos;
import com.aether.engine.world.ChunkRegionScanner.RegionBox;
import com.aether.engine.world.WorldEditEngine.BiomeFillOptions;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;


class BiomeFillTest {
    @Test void missingColumnsFailInsideTheRollbackBoundary() {
        WorldEditEngine.requireCompleteFill(2, 2);
        assertThrows(IllegalStateException.class, () -> WorldEditEngine.requireCompleteFill(2, 1));
    }

    private static final RegionBox REGION = new RegionBox(-16, -64, 0, 31, 319, 15);
    private static final BiomeFillOptions EXISTING = new BiomeFillOptions(false, true, 2);

    private static World world(UUID id, boolean loaded, CompletableFuture<Chunk> middle) {
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (self, method, args) -> switch (method.getName()) {
                    case "getUID" -> id;
                    case "getMinHeight" -> -64;
                    case "getMaxHeight" -> 320;
                    case "isChunkLoaded" -> loaded && (int) args[0] < 0;
                    case "getChunkAtAsync" -> {
                        assertEquals(false, args[2]);
                        yield (int) args[0] == 0 ? middle : CompletableFuture.completedFuture(null);
                    }
                    default -> throw new AssertionError(method.getName());
                });
    }

    @Test void missingChunksAreExcludedBeforePricingAndThePlanCannotExpand() {
        var pending = new CompletableFuture<Chunk>();
        var world = world(UUID.randomUUID(), true, pending);
        var queue = new ArrayList<Runnable>();
        var result = BiomeFillPlan.prepare(world, REGION, EXISTING, queue::add);
        assertFalse(result.isDone());
        assertTrue(queue.isEmpty());
        pending.complete((Chunk) Proxy.newProxyInstance(Chunk.class.getClassLoader(), new Class<?>[]{Chunk.class},
                (self, method, args) -> { throw new AssertionError(method.getName()); }));
        assertFalse(result.isDone());
        queue.removeFirst().run();
        var plan = result.join();
        assertEquals(3, plan.requestedChunks());
        assertEquals(2, plan.chunkCount());
        assertEquals(REGION, plan.box());
        assertEquals(world.getUID(), plan.worldId());
        plan.chunkKeys()[0] = PackedPos.packChunk(1, 0);
        assertArrayEquals(new long[]{PackedPos.packChunk(-1, 0), PackedPos.packChunk(0, 0)}, plan.checkedKeys(world));
        assertThrows(IllegalArgumentException.class, () -> plan.checkedKeys(world(UUID.randomUUID(), true, pending)));
    }

    @Test void emptyPlansCannotBeCommittedAndProbeFailuresAreNotAbsentChunks() {
        var empty = world(UUID.randomUUID(), false, CompletableFuture.completedFuture(null));
        var plan = BiomeFillPlan.prepare(empty, REGION, EXISTING, Runnable::run).join();
        assertEquals(0, plan.chunkCount());
        assertThrows(IllegalStateException.class, () -> plan.checkedKeys(empty));
        var failed = world(UUID.randomUUID(), false, CompletableFuture.failedFuture(new IllegalStateException("io")));
        var result = BiomeFillPlan.prepare(failed, REGION, EXISTING, Runnable::run);
        assertThrows(CompletionException.class, result::join);
        var all = BiomeFillPlan.prepare(failed, REGION, BiomeFillOptions.DEFAULT, Runnable::run).join();
        assertEquals(3, all.chunkCount());
    }
}
