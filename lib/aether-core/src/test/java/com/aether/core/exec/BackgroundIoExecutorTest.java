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
        var fatal = new AssertionError("second");
        pending.completeExceptionally(fatal);
        assertSame(first, assertThrows(CompletionException.class, result::join).getCause());
        assertEquals(List.of(1, 2, 3, 4, 5, 6), calls);
        assertEquals(2, first.getSuppressed().length);
        assertSame(fatal, first.getSuppressed()[0]);
        assertEquals("later", first.getSuppressed()[1].getMessage());
        assertThrows(IllegalArgumentException.class, () -> BackgroundIoExecutor.forEachAsync(List.of(), 0, i -> pending));
    }

    @Test void closingRejectsCallerClaimedWorkToo() {
        var io = new BackgroundIoExecutor("closed", 1);
        io.close();
        var jobs = BackgroundIoExecutor.cooperativeBatch(io, 3, i -> fail("Unexpected job " + i));
        assertEquals(3, jobs.size());
        for (var job : jobs) assertInstanceOf(IllegalStateException.class, job.exceptionNow());
    }

    @Test void serialFailureStillProcessesTheRestOfThePageAndTheNextPage() {
        var calls = new ArrayList<Integer>();
        var first = new IllegalStateException("cannot settle");
        var page = BackgroundIoExecutor.forEachAsync(List.of(1, 2), 1, value -> {
            calls.add(value);
            if (value == 1) return CompletableFuture.failedFuture(first);
            return CompletableFuture.completedFuture(null);
        });
        var result = BackgroundIoExecutor.continueAfter(page, () -> {
            calls.add(3);
            return CompletableFuture.completedFuture(null);
        });
        assertSame(first, result.exceptionNow());
        assertEquals(List.of(1, 2, 3), calls);
    }
}
