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
import java.util.function.Consumer;

/**
 * Concurrent-ingress write-behind batcher offloading high-frequency state mutations (ledger entries,
 * chest/quest deltas) onto {@link BackgroundIoExecutor} in strictly ordered chunks, with guaranteed
 * post-commit synchronous drain on {@link #close()}.
 */
@ThreadSafe
public final class WriteBehindBatcher<T> implements AutoCloseable {

    private final BackgroundIoExecutor io;
    private final int maxBatchSize;
    private final int triggerThreshold;
    private final Consumer<List<T>> flusher;
    private final Consumer<Throwable> errorHandler;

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
        this.maxBatchSize = Math.max(1, maxBatchSize);
        this.triggerThreshold = Math.max(1, triggerThreshold);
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
            queue.add(item);
            count = pendingCount.incrementAndGet();
        } finally {
            readLock.unlock();
        }
        if (count >= triggerThreshold) {
            scheduleAsyncDrain();
        }
    }

    public int pendingEstimate() {
        return Math.max(0, pendingCount.get());
    }

    /** Requests an asynchronous ordered drain on the virtual-thread IO executor. */
    public CompletableFuture<Integer> flushAsync() {
        return io.supply(this::flushNow);
    }

    /**
     * Synchronously waits for any in-flight drain to finish and flushes every remaining queued item.
     * Guarantees post-commit visibility before returning.
     */
    public int flushNow() {
        drainLock.lock();
        try {
            return drainWhileOwned();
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
        flushNow();
    }

    private void scheduleAsyncDrain() {
        if (!drainScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            io.execute(() -> {
                try {
                    flushNow();
                } finally {
                    drainScheduled.set(false);
                    if (!queue.isEmpty() && !closed.get()) {
                        scheduleAsyncDrain();
                    }
                }
            });
        } catch (Throwable rejected) {
            drainScheduled.set(false);
            errorHandler.accept(rejected);
            if (rejected instanceof Error err) {
                throw err;
            }
        }
    }

    private int drainWhileOwned() {
        int flushedTotal = 0;
        List<T> batch = new ArrayList<>(Math.min(maxBatchSize, 64));
        while (true) {
            batch.clear();
            while (batch.size() < maxBatchSize) {
                T item = queue.poll();
                if (item == null) {
                    break;
                }
                pendingCount.decrementAndGet();
                batch.add(item);
            }
            if (batch.isEmpty()) {
                return flushedTotal;
            }
            if (flushBatchWithRetry(batch)) {
                flushedTotal += batch.size();
            }
        }
    }

    private boolean flushBatchWithRetry(List<T> batch) {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                flusher.accept(batch);
                return true;
            } catch (Throwable failure) {
                if (failure instanceof Error err) {
                    errorHandler.accept(err);
                    throw err;
                }
                if (attempt == 1) {
                    errorHandler.accept(failure);
                }
            }
        }
        return false;
    }
}
