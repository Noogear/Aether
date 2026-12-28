package com.aether.core.exec;

import com.aether.core.contract.ThreadContracts.AsyncOnly;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * Managed Java 25 virtual-thread executor with bounded bulkhead isolation for blocking I/O
 * (SQL, local disk, external HTTP/network). Supports shared lifecycle management with per-domain
 * ({@link #lane(IoDomain)}) and per-plugin ({@link #bulkhead(String, int)}) independent
 * {@link Semaphore} permits so slow network/disk work can never starve hot database queries.
 */
@AsyncOnly
public final class BackgroundIoExecutor implements Executor, AutoCloseable {

    /** Standard latency-isolated I/O bulkhead domains. */
    public enum IoDomain {
        /** Relational database queries and write-behind persistence. */
        DATABASE("db", 12),
        /** Local YAML config reloads, lazy config directories, and schematic disk I/O. */
        DISK("disk", Math.min(16, Math.max(4, Runtime.getRuntime().availableProcessors() * 2))),
        /** External HTTP APIs, Mojang skin fetches, webhooks, and cross-server sync. */
        NETWORK("net", 48),
        /** Root general-purpose lane. */
        GENERAL("general", 32);

        private final String suffix;
        private final int defaultConcurrency;

        IoDomain(String suffix, int defaultConcurrency) {
            this.suffix = suffix;
            this.defaultConcurrency = defaultConcurrency;
        }

        public String suffix() { return suffix; }
        public int defaultConcurrency() { return defaultConcurrency; }
    }

    private final String name;
    private final int maxConcurrency;
    private final ExecutorService virtualExecutor;
    private final Semaphore concurrencyLimit;
    private final @Nullable BackgroundIoExecutor parent;
    private final ConcurrentHashMap<IoDomain, BackgroundIoExecutor> domainLanes = new ConcurrentHashMap<>();
    private final Set<BackgroundIoExecutor> children = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    public BackgroundIoExecutor(String threadPrefix, int maxConcurrentOps) {
        this(threadPrefix, maxConcurrentOps, null);
    }

    private BackgroundIoExecutor(String threadPrefix, int maxConcurrentOps, @Nullable BackgroundIoExecutor parent) {
        this.name = Objects.requireNonNull(threadPrefix, "threadPrefix");
        if (maxConcurrentOps < 1) {
            throw new IllegalArgumentException("maxConcurrentOps must be >= 1: " + maxConcurrentOps);
        }
        this.maxConcurrency = maxConcurrentOps;
        this.parent = parent;
        this.concurrencyLimit = new Semaphore(this.maxConcurrency);
        this.virtualExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name(this.name + "-", 0).factory()
        );
    }

    /** Returns the cached, latency-isolated bulkhead lane for {@code domain}. */
    public BackgroundIoExecutor lane(IoDomain domain) {
        Objects.requireNonNull(domain, "domain");
        if (domain == IoDomain.GENERAL) return this;
        ensureOpen();
        return domainLanes.computeIfAbsent(domain, d -> bulkhead(d.suffix(), d.defaultConcurrency()));
    }

    /**
     * Creates a dedicated child bulkhead with its own {@link Semaphore} cap and virtual-thread name prefix.
     * Closing the returned child drains only that lane; closing this parent cascades shutdown to all children.
     */
    public BackgroundIoExecutor bulkhead(String laneName, int maxConcurrentOps) {
        Objects.requireNonNull(laneName, "laneName");
        ensureOpen();
        String trimmed = laneName.strip();
        if (trimmed.isEmpty()) throw new IllegalArgumentException("laneName must not be blank");
        BackgroundIoExecutor child = new BackgroundIoExecutor(name + "-" + trimmed, maxConcurrentOps, this);
        children.add(child);
        if (closed.get()) {
            child.close();
            ensureOpen();
        }
        return child;
    }

    /** Runs independent I/O jobs, letting the caller claim queued work before waiting on the same pool. */
    public static <T> List<CompletableFuture<T>> cooperativeBatch(Executor executor, int count, IntFunction<T> action) {
        var results = new ArrayList<CompletableFuture<T>>(count);
        var jobs = new ArrayList<FutureTask<Void>>(count);
        Executor schedule = command -> {
            if (isShutdown(executor)) throw new IllegalStateException("Executor is shut down");
            var job = new FutureTask<Void>(command, null);
            jobs.add(job);
            if (jobs.size() == count) return;
            try {
                executor.execute(job);
            } catch (RejectedExecutionException busy) {
                if (isShutdown(executor)) {
                    job.cancel(false);
                    throw new IllegalStateException("Executor is shut down", busy);
                }
                job.run();
            } catch (IllegalStateException closed) {
                job.cancel(false);
                throw closed;
            }
        };
        for (int slot = 0; slot < count; slot++) {
            int index = slot;
            try {
                results.add(CompletableFuture.supplyAsync(() -> action.apply(index), schedule));
            } catch (IllegalStateException closed) {
                results.add(CompletableFuture.failedFuture(closed));
            }
        }
        jobs.reversed().forEach(FutureTask::run);
        return results;
    }

    private static boolean isShutdown(Executor executor) {
        return executor instanceof ExecutorService pool && pool.isShutdown()
                || executor instanceof BackgroundIoExecutor io && io.isShutdown();
    }

    /** Starts the next operation even after failure and reports the first failure after both complete. */
    public static CompletableFuture<Void> continueAfter(CompletableFuture<Void> prior, Supplier<CompletableFuture<Void>> next) {
        var step = prior.handle((ignored, error) -> next.get()).thenCompose(Function.identity());
        return collectFailures(prior, step);
    }

    /**
     * Runs independent asynchronous I/O in bounded waves. A failed operation does not skip later work.
     * Unlike cooperativeBatch, the operation already schedules its own I/O. Keep the input stable until completion.
     */
    public static <T> CompletableFuture<Void> forEachAsync(List<T> items, int width, Function<T, CompletableFuture<Void>> action) {
        if (width < 1) throw new IllegalArgumentException("Batch width must be positive");
        var tail = CompletableFuture.<Void>completedFuture(null);
        for (int from = 0; from < items.size();) {
            int start = from;
            int end = from + Math.min(width, items.size() - from);
            tail = continueAfter(tail, () -> {
                if (width == 1) return action.apply(items.get(start));
                var wave = new CompletableFuture<?>[end - start];
                for (int i = start; i < end; i++) {
                    wave[i - start] = CompletableFuture.completedFuture(items.get(i)).thenCompose(action);
                }
                return collectFailures(wave);
            });
            from = end;
        }
        return tail;
    }

    private static CompletableFuture<Void> collectFailures(CompletableFuture<?>... tasks) {
        return CompletableFuture.allOf(tasks).whenComplete((ignored, error) -> {
            if (error == null) return;
            Throwable first = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
            for (var task : tasks) {
                if (task.isCompletedExceptionally() && !task.isCancelled()) {
                    Throwable cause = task.exceptionNow();
                    if (cause != first) first.addSuppressed(cause);
                }
            }
        });
    }

    public String name() { return name; }
    public int maxConcurrency() { return maxConcurrency; }
    public int availablePermits() { return concurrencyLimit.availablePermits(); }
    public int activeCount() { return maxConcurrency - concurrencyLimit.availablePermits(); }

    @Override
    public void execute(Runnable command) {
        Objects.requireNonNull(command, "command");
        ensureOpen();
        virtualExecutor.execute(() -> {
            // Executor.execute has no cancellation handle: every accepted command must run.
            concurrencyLimit.acquireUninterruptibly();
            try {
                command.run();
            } finally {
                concurrencyLimit.release();
            }
        });
    }

    public <T> CompletableFuture<T> supply(Supplier<T> supplier) {
        Objects.requireNonNull(supplier, "supplier");
        ensureOpen();
        return CompletableFuture.supplyAsync(() -> supplyBounded(supplier), virtualExecutor);
    }

    public CompletableFuture<Void> run(Runnable action) {
        Objects.requireNonNull(action, "action");
        return supply(() -> {
            action.run();
            return null;
        });
    }

    public boolean isShutdown() {
        return closed.get() || virtualExecutor.isShutdown();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (parent != null) parent.children.remove(this);
        java.util.List<BackgroundIoExecutor> all = new java.util.ArrayList<>();
        collectAndInitiateShutdown(all);
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        for (BackgroundIoExecutor node : all) {
            node.awaitExecutorShutdown(deadlineNanos);
        }
    }

    private void collectAndInitiateShutdown(java.util.List<BackgroundIoExecutor> out) {
        closed.set(true);
        for (BackgroundIoExecutor child : children) {
            child.collectAndInitiateShutdown(out);
        }
        children.clear();
        domainLanes.clear();
        virtualExecutor.shutdown();
        out.add(this);
    }

    private void awaitExecutorShutdown(long deadlineNanos) {
        long remaining = Math.max(1L, deadlineNanos - System.nanoTime());
        try {
            if (!virtualExecutor.awaitTermination(remaining, TimeUnit.NANOSECONDS)) {
                virtualExecutor.shutdownNow();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            virtualExecutor.shutdownNow();
        }
    }

    private void ensureOpen() {
        if (isShutdown()) {
            throw new IllegalStateException("BackgroundIoExecutor '" + name + "' is shut down");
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
            if (acquired) concurrencyLimit.release();
        }
    }
}
