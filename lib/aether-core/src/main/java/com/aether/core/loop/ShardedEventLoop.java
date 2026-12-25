package com.aether.core.loop;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.loop.ShardTicker.TickSlot;
import io.netty.util.concurrent.FastThreadLocal;
import io.netty.util.concurrent.FastThreadLocalThread;
import io.netty.util.internal.PlatformDependent;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Single-threaded engine frame loop backed by a dedicated {@link ShardThread} ({@link FastThreadLocalThread}).
 * Handles in-memory packet/scene frame coalescing and an optional 20Hz periodic {@link ShardTicker}
 * without extra timer threads; idle shards park with zero CPU wakeups when no periodic tasks exist.
 */
@ThreadSafe
public final class ShardedEventLoop implements Executor, AutoCloseable {

    public static final long TICK_INTERVAL_NANOS = 50_000_000L;
    private static final int MAX_BATCH_PER_FRAME = 256;

    /** Dedicated worker thread type enabling O(1) ownership verification without ThreadLocal scans or Netty API leakage. */
    static final class ShardThread extends FastThreadLocalThread {
        private final ShardedEventLoop owner;

        ShardThread(ShardedEventLoop owner, Runnable target, String name) {
            super(target, name);
            this.owner = owner;
            setDaemon(true);
        }

        ShardedEventLoop owner() {
            return owner;
        }
    }

    private final int index;
    private final String name;
    private final ShardTicker ticker;
    /** Array-backed JCTools MPSC queue provided natively by Netty. */
    private final Queue<Runnable> queue = PlatformDependent.newMpscQueue();
    private final Consumer<Throwable> errorHandler;
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean parked = new AtomicBoolean(false);
    private volatile @Nullable Runnable frameEndHook;
    private volatile @Nullable ShardThread worker;

    public ShardedEventLoop(
            int index,
            String name,
            @Nullable Runnable frameEndHook,
            Consumer<Throwable> errorHandler
    ) {
        this(
                index,
                Objects.requireNonNull(name, "name"),
                frameEndHook,
                Objects.requireNonNull(errorHandler, "errorHandler"),
                TICK_INTERVAL_NANOS
        );
    }

    ShardedEventLoop(
            int index,
            String name,
            @Nullable Runnable frameEndHook,
            Consumer<Throwable> errorHandler,
            long tickIntervalNanos
    ) {
        this.index = index;
        this.name = name;
        this.frameEndHook = frameEndHook;
        this.errorHandler = errorHandler;
        this.ticker = new ShardTicker(tickIntervalNanos);
    }

    public int index() { return index; }
    public String name() { return name; }
    public boolean isRunning() { return running.get(); }
    public void setFrameEndHook(@Nullable Runnable hook) { this.frameEndHook = hook; }
    public int registeredTickCount() { return ticker.publishedCount(); }

    public synchronized void start() {
        if (closed.get() || !running.compareAndSet(false, true)) return;
        ShardThread thread = new ShardThread(this, this::runLoop, name);
        this.worker = thread;
        thread.start();
    }

    @HotPath
    public boolean inEventLoop() {
        return Thread.currentThread() == worker;
    }

    /**
     * Registers a periodic 20Hz task executed exclusively on this shard thread, followed by a single
     * frame-end flush across all tasks in the same tick. Closing the returned handle detaches in O(1).
     */
    public Registration registerTick(Runnable task) {
        Objects.requireNonNull(task, "task");
        if (closed.get()) {
            throw new IllegalStateException("ShardedEventLoop '" + name + "' is closed");
        }
        TickSlot slot = new TickSlot(task);
        if (inEventLoop()) {
            ticker.add(slot);
        } else {
            enqueueInternal(() -> {
                if (!closed.get()) ticker.add(slot);
            });
        }
        return () -> cancelTickSlot(slot);
    }

    @HotPath
    @Override
    public void execute(Runnable command) {
        Objects.requireNonNull(command, "command");
        if (!running.get()) {
            if (worker == null && !closed.get()) {
                throw new IllegalStateException("ShardedEventLoop '" + name + "' has not been started");
            }
            throw new RejectedExecutionException("ShardedEventLoop '" + name + "' is stopped");
        }
        enqueueInternal(command);
    }

    /** Admits lifecycle work atomically with shutdown. Ordinary frame submissions stay lock-free. */
    public synchronized boolean tryExecute(Runnable task) {
        if (!running.get()) return false;
        enqueueInternal(task);
        return true;
    }

    /** Runs cleanup on the shard, or after the final drain if shutdown has already started. */
    public void dispose(Runnable cleanup) {
        if (tryExecute(cleanup)) return;
        if (worker == null) cleanup.run();
        else stopped.thenRun(() -> runTaskSafely(cleanup));
    }

    /** Queues an ordered request, including calls made from an event callback on this shard. */
    public <T> CompletableFuture<T> submit(Supplier<T> action, long timeout, TimeUnit unit) {
        var result = new CompletableFuture<T>();
        if (!tryExecute(() -> {
            if (result.isDone()) return;
            try {
                result.complete(action.get());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
                if (failure instanceof Error fatal) throw fatal;
            }
        })) result.completeExceptionally(new RejectedExecutionException(name + " is stopped"));
        return result.orTimeout(timeout, unit);
    }

    @Override
    public synchronized void close() {
        closed.set(true);
        if (!running.compareAndSet(true, false)) return;
        ShardThread t = worker;
        if (t != null) LockSupport.unpark(t);
    }

    public boolean awaitTermination(long timeout, TimeUnit unit) {
        ShardThread t = worker;
        if (t == null || !t.isAlive()) return true;
        try {
            t.join(Math.max(1L, unit.toMillis(timeout)));
            return !t.isAlive();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void enqueueInternal(Runnable command) {
        queue.offer(command); // JCTools MPSC offer performs producer-index CAS (StoreLoad barrier before parked.get)
        if (parked.get() && parked.compareAndSet(true, false)) {
            ShardThread t = worker;
            if (t != null) LockSupport.unpark(t);
        }
    }

    private void cancelTickSlot(TickSlot slot) {
        if (!slot.cancelled.compareAndSet(false, true)) return;
        if (inEventLoop()) {
            if (ticker.isTicking()) ticker.requestCompaction();
            else ticker.remove(slot);
        } else if (running.get()) {
            enqueueInternal(() -> ticker.remove(slot));
        }
    }

    private void runLoop() {
        try {
            while (running.get() || !queue.isEmpty()) {
                int processed = drainFrame();
                boolean ticked = running.get() && ticker.runDue(this::runTaskSafely);
                if (processed > 0 || ticked) {
                    invokeFrameEndHook();
                } else if (running.get()) {
                    parkUntilWork();
                }
            }
            invokeFrameEndHook();
        } finally {
            running.set(false);
            ticker.clear();
            stopped.complete(null);
            FastThreadLocal.removeAll();
        }
    }

    private int drainFrame() {
        int count = 0;
        Runnable task;
        while (count < MAX_BATCH_PER_FRAME && (task = queue.poll()) != null) {
            count++;
            runTaskSafely(task);
        }
        return count;
    }

    private void parkUntilWork() {
        parked.set(true);
        try {
            if (!queue.isEmpty() || !running.get()) return;
            if (ticker.isEmpty()) {
                LockSupport.park();
            } else {
                long remaining = ticker.remainingNanos();
                if (remaining > 0L) LockSupport.parkNanos(remaining);
            }
        } finally {
            parked.set(false);
        }
    }

    private void invokeFrameEndHook() {
        Runnable hook = this.frameEndHook;
        if (hook != null) runTaskSafely(hook);
    }

    private void runTaskSafely(Runnable task) {
        try {
            task.run();
        } catch (Throwable failure) {
            errorHandler.accept(failure);
            if (failure instanceof Error err) throw err;
        }
    }
}
