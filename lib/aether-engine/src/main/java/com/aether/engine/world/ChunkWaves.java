package com.aether.engine.world;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.IntFunction;

/** Bounds both read-only chunk planning and leased mutations, awaiting every accepted operation on failure. */
final class ChunkWaves {
    private ChunkWaves() {}

    static CompletableFuture<Void> run(int count, int size, Executor next, IntFunction<CompletableFuture<Void>> op) {
        return run(0, count, size, next, op);
    }

    private static CompletableFuture<Void> run(int offset, int count, int size, Executor next,
                                               IntFunction<CompletableFuture<Void>> op) {
        if (offset >= count) return CompletableFuture.completedFuture(null);
        int end = offset + Math.min(size, count - offset);
        var wave = submitWave(offset, end, op);
        if (end == count) return wave;
        // Warm chunks can complete inline. Yield before starting another wave on the same thread.
        return wave.thenComposeAsync(ignored -> run(end, count, size, next, op), next);
    }

    static CompletableFuture<Void> submitWave(int offset, int end, IntFunction<CompletableFuture<Void>> submit) {
        var accepted = new CompletableFuture<?>[end - offset];
        for (int i = offset; i < end; i++) {
            try {
                accepted[i - offset] = submit.apply(i);
            } catch (RuntimeException | Error failure) {
                // Already accepted mutations own the lease until the entire submitted prefix settles.
                accepted[i - offset] = CompletableFuture.failedFuture(failure);
                return CompletableFuture.allOf(java.util.Arrays.copyOf(accepted, i - offset + 1));
            }
        }
        return CompletableFuture.allOf(accepted);
    }

}
