package com.aether.core.exec;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

class BackgroundIoExecutorTest {
    @Test void waitsForWholeWavesAndFinishesLaterWorkAfterSyncAndAsyncFailures() {
        var calls = new ArrayList<Integer>();
        var pending = new CompletableFuture<Void>();
        var first = new IllegalStateException("first");
        var batch = BackgroundIoExecutor.forEachAsync(List.of(1, 2, 3, 4, 5), 2, i -> {
            calls.add(i);
            if (i == 1) throw first;
            if (i == 2) return pending;
            if (i == 4) return CompletableFuture.failedFuture(new IllegalStateException("later"));
            return CompletableFuture.completedFuture(null);
        });
        var result = BackgroundIoExecutor.continueAfter(batch, () -> {
            calls.add(6);
            return CompletableFuture.completedFuture(null);
        });
        assertEquals(List.of(1, 2), calls);
        assertFalse(result.isDone());
        pending.complete(null);
        assertSame(first, assertThrows(CompletionException.class, result::join).getCause());
        assertEquals(List.of(1, 2, 3, 4, 5, 6), calls);
        assertThrows(IllegalArgumentException.class, () -> BackgroundIoExecutor.forEachAsync(List.of(), 0, i -> pending));
    }
}
