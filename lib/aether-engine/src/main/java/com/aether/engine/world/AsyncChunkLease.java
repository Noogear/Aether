package com.aether.engine.world;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ObjectHashTable;
import com.aether.core.contract.ThreadContracts.ThreadSafe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Non-blocking, deadlock-free async per-chunk reservation queue backed by Moonrise/Leafpile
 * {@link ConcurrentChainedLong2ObjectHashTable}. Overlapping async chunk operations serialize cleanly
 * via chained {@link CompletableFuture} tails without ever blocking a tick or region thread, while
 * disjoint chunk ranges run 100% concurrently.
 */
@ThreadSafe
final class AsyncChunkLease {

    record Reservation(CompletableFuture<Void> ready, Runnable release) {}

    private final Map<UUID, ConcurrentChainedLong2ObjectHashTable<CompletableFuture<Void>>> worldTails =
            new ConcurrentHashMap<>();

    Reservation reserve(UUID worldId, long[] chunkKeys) {
        if (chunkKeys.length == 0) {
            return new Reservation(CompletableFuture.completedFuture(null), () -> {});
        }
        long[] uniqueSorted = deduplicateSorted(chunkKeys);
        ConcurrentChainedLong2ObjectHashTable<CompletableFuture<Void>> tails =
                worldTails.computeIfAbsent(worldId, ignored -> new ConcurrentChainedLong2ObjectHashTable<>());

        CompletableFuture<Void> myDone = new CompletableFuture<>();
        List<CompletableFuture<Void>> predecessors = null;
        // Two concurrent reservations must see the same predecessor order on every shared chunk.
        synchronized (tails) {
            for (long key : uniqueSorted) {
                CompletableFuture<Void> prev = tails.put(key, myDone);
                if (prev != null && !prev.isDone()) {
                    if (predecessors == null) predecessors = new ArrayList<>(uniqueSorted.length);
                    predecessors.add(prev);
                }
            }
        }
        CompletableFuture<Void> ready = (predecessors == null)
                ? CompletableFuture.completedFuture(null)
                : CompletableFuture.allOf(predecessors.toArray(CompletableFuture[]::new))
                        .handle((ignored, err) -> null);

        Runnable release = () -> {
            for (long key : uniqueSorted) {
                tails.remove(key, myDone);
            }
            myDone.complete(null);
        };
        return new Reservation(ready, release);
    }

    int inFlightChunks(UUID worldId) {
        ConcurrentChainedLong2ObjectHashTable<CompletableFuture<Void>> tails = worldTails.get(worldId);
        return tails != null ? tails.size() : 0;
    }

    void removeWorld(UUID worldId) {
        worldTails.remove(worldId);
    }

    private static long[] deduplicateSorted(long[] raw) {
        long[] copy = raw.clone();
        Arrays.sort(copy);
        int unique = 1;
        for (int i = 1; i < copy.length; i++) {
            if (copy[i] != copy[unique - 1]) copy[unique++] = copy[i];
        }
        return unique == copy.length ? copy : Arrays.copyOf(copy, unique);
    }
}
