package com.aether.core.db;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.exec.BackgroundIoExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Concurrent-ingress write-behind batcher offloading high-frequency state mutations (ledger entries,
 * chest/quest deltas) onto {@link BackgroundIoExecutor} in strictly ordered chunks, with bounded retries
 * and synchronous drain on {@link #close()}.
 */
@ThreadSafe
public final class WriteBehindBatcher<T> implements AutoCloseable {

    private final List<T> retained = new ArrayList<>();
    private final BackgroundIoExecutor io;
    private final int capacity;
    private volatile long retryAfter;
    private int failures;
    private static final int RETRIES = 2;
    private final int maxBatchSize;
    private final int triggerThreshold;
    private final Consumer<List<T>> flusher;
    private final Consumer<Throwable> errorHandler;

    private final java.util.Set<CompletableFuture<Void>> producers = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<T> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pendingCount = new AtomicInteger();
    private final AtomicBoolean drainScheduled = new AtomicBoolean(false);
    private final ReentrantLock drainLock = new ReentrantLock();
    private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public WriteBehindBatcher(
            BackgroundIoExecutor io,
            int maxBatchSize,
            int triggerThreshold,
            Consumer<List<T>> flusher,
            Consumer<Throwable> errorHandler
    ) {
        this.io = Objects.requireNonNull(io, "io");
        if (maxBatchSize < 1) {
            throw new IllegalArgumentException("maxBatchSize must be >= 1: " + maxBatchSize);
        }
        if (triggerThreshold < 1) {
            throw new IllegalArgumentException("triggerThreshold must be >= 1: " + triggerThreshold);
        }
        this.maxBatchSize = maxBatchSize;
        this.triggerThreshold = triggerThreshold;
        this.capacity = Math.max(65536, Math.max(this.maxBatchSize, this.triggerThreshold));
        this.flusher = Objects.requireNonNull(flusher, "flusher");
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
    }

    /** Enqueues an item without blocking drains; schedules an async drain once {@code triggerThreshold} is met. */
    public void enqueue(T item) {
        Objects.requireNonNull(item, "item");
        int count;
        var readLock = lifecycleLock.readLock();
        readLock.lock();
        try {
            if (closed.get()) {
                throw new IllegalStateException("WriteBehindBatcher is closed");
            }
            count = pendingCount.incrementAndGet();
            if (count > capacity) {
                pendingCount.decrementAndGet();
                throw new java.util.concurrent.RejectedExecutionException("Write backlog at capacity");
            }
            queue.add(item);
        } finally {
            readLock.unlock();
        }
        if (count >= triggerThreshold && isRetryDue()) {
            scheduleAsyncDrain();
        }
    }

    public int pendingEstimate() {
        return pendingCount.get();
    }

    /** Coalesces non-blocking housekeeping. Explicit flushes always await their commit. */
    public void flushIfPending() {
        if (pendingCount.get() == 0 || closed.get()) return;
        if (isRetryDue()) scheduleAsyncDrain();
    }

    private boolean isRetryDue() {
        long deadline = retryAfter;
        return deadline == 0L || System.nanoTime() - deadline >= 0L;
    }

    /** Includes work that is still preparing a write when a consumer requests a recovery barrier. */
    public <R> CompletableFuture<R> submit(java.util.function.Supplier<R> operation) {
        var done = new CompletableFuture<Void>();
        producers.add(done);
        return CompletableFuture.completedFuture(operation).thenCompose(io::supply).whenComplete((v, error) -> {
            producers.remove(done);
            done.complete(null);
        }).copy();
    }

    /** Waits for already accepted producers before draining the ordered write queue. */
    public CompletableFuture<Integer> flushAsync() {
        if (producers.isEmpty()) return io.supply(this::flushNow);
        return CompletableFuture.allOf(producers.toArray(CompletableFuture[]::new)).thenCompose(v -> io.supply(this::flushNow));
    }

    /**
     * Synchronously waits for any in-flight drain to finish and flushes every remaining queued item.
     * Guarantees post-commit visibility before returning.
     */
    public int flushNow() {
        return flushWhile(() -> true);
    }

    /** Drains ordered batches until the caller's write has been acknowledged or the queue is empty. */
    public int flushWhile(BooleanSupplier pending) {
        drainLock.lock();
        try {
            return drainWhileOwned(pending);
        } finally {
            drainLock.unlock();
        }
    }

    @Override
    public void close() {
        var writeLock = lifecycleLock.writeLock();
        writeLock.lock();
        try {
            closed.set(true);
        } finally {
            writeLock.unlock();
        }
        for (int attempt = 0; ; attempt++) {
            try {
                flushNow();
                return;
            } catch (RuntimeException failure) {
                if (attempt >= RETRIES) throw failure;
            }
        }
    }

    private void retryLater() {
        long deadline = System.nanoTime() + 1_000_000_000L;
        final long scheduledDeadline = deadline == 0L ? 1L : deadline;
        retryAfter = scheduledDeadline;
        if (closed.get() || ++failures > RETRIES) return;
        CompletableFuture.delayedExecutor(1, java.util.concurrent.TimeUnit.SECONDS, task -> {
            if (closed.get()) return;
            try {
                io.execute(task);
            } catch (java.util.concurrent.RejectedExecutionException | IllegalStateException rejected) {
                if (!closed.get()) errorHandler.accept(rejected);
            }
        }).execute(() -> {
            if (scheduledDeadline == retryAfter && !closed.get() && drainScheduled.compareAndSet(false, true)) runDrain();
        });
    }

    private void scheduleAsyncDrain() {
        if (!drainScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            io.execute(this::runDrain);
        } catch (Throwable rejected) {
            drainScheduled.set(false);
            errorHandler.accept(rejected);
            if (rejected instanceof Error err) {
                throw err;
            }
        }
    }

    private void runDrain() {
        try {
            flushNow();
        } catch (RuntimeException reported) {
            // Explicit flush and close propagate the failure. The batch remains at the head.
            return;
        } finally {
            drainScheduled.set(false);
            if (retryAfter == 0 && !queue.isEmpty() && !closed.get()) scheduleAsyncDrain();
        }
    }

    private int drainWhileOwned(BooleanSupplier pending) {
        int flushed = 0;
        while (pending.getAsBoolean()) {
            if (retained.isEmpty()) {
                while (retained.size() < maxBatchSize) {
                    T item = queue.poll();
                    if (item == null) break;
                    retained.add(item);
                }
            }
            if (retained.isEmpty()) return flushed;
            try {
                flusher.accept(retained);
            } catch (RuntimeException | Error failure) {
                retryLater();
                errorHandler.accept(failure);
                throw failure;
            }
            retryAfter = 0;
            failures = 0;
            flushed += retained.size();
            pendingCount.addAndGet(-retained.size());
            retained.clear();
        }
        return flushed;
    }
}
