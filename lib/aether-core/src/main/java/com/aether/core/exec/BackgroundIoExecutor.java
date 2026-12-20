package com.aether.core.exec;

import com.aether.core.contract.ThreadContracts.AsyncOnly;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Managed Java 25 virtual-thread executor with bounded concurrency for blocking I/O (SQL, disk, HTTP).
 */
@AsyncOnly
public final class BackgroundIoExecutor implements Executor, AutoCloseable {

    private final ExecutorService virtualExecutor;
    private final Semaphore concurrencyLimit;

    public BackgroundIoExecutor(String threadPrefix, int maxConcurrentOps) {
        Objects.requireNonNull(threadPrefix, "threadPrefix");
        int permits = Math.max(1, maxConcurrentOps);
        this.concurrencyLimit = new Semaphore(permits);
        this.virtualExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name(threadPrefix + "-", 0).factory()
        );
    }

    @Override
    public void execute(Runnable command) {
        Objects.requireNonNull(command, "command");
        virtualExecutor.execute(() -> runBounded(command));
    }

    public <T> CompletableFuture<T> supply(Supplier<T> supplier) {
        Objects.requireNonNull(supplier, "supplier");
        return CompletableFuture.supplyAsync(() -> supplyBounded(supplier), virtualExecutor);
    }

    public CompletableFuture<Void> run(Runnable action) {
        Objects.requireNonNull(action, "action");
        return CompletableFuture.runAsync(() -> runBounded(action), virtualExecutor);
    }

    public boolean isShutdown() {
        return virtualExecutor.isShutdown();
    }

    @Override
    public void close() {
        virtualExecutor.shutdown();
        try {
            if (!virtualExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                virtualExecutor.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            virtualExecutor.shutdownNow();
        }
    }

    private void runBounded(Runnable action) {
        boolean acquired = false;
        try {
            concurrencyLimit.acquire();
            acquired = true;
            action.run();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (acquired) {
                concurrencyLimit.release();
            }
        }
    }

    private <T> T supplyBounded(Supplier<T> supplier) {
        boolean acquired = false;
        try {
            concurrencyLimit.acquire();
            acquired = true;
            return supplier.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Background I/O task interrupted", interrupted);
        } finally {
            if (acquired) {
                concurrencyLimit.release();
            }
        }
    }
}
