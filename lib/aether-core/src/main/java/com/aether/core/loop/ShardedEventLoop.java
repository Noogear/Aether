package com.aether.core.loop;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import io.netty.util.concurrent.FastThreadLocal;
import io.netty.util.concurrent.FastThreadLocalThread;
import io.netty.util.internal.PlatformDependent;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Single-threaded engine frame loop backed by a dedicated {@link ShardThread} ({@link FastThreadLocalThread}).
 * Strictly scoped to pure in-memory high-throughput packet/scene frame coalescing (never general business IO).
 */
@ThreadSafe
public final class ShardedEventLoop implements Executor, AutoCloseable {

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
    /** Zero-node-allocation JCTools MPSC array queue provided natively by Netty. */
    private final Queue<Runnable> queue = PlatformDependent.newMpscQueue();
    private final Consumer<Throwable> errorHandler;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean parked = new AtomicBoolean(false);
    private volatile @Nullable Runnable frameEndHook;
    private volatile @Nullable ShardThread worker;

    public ShardedEventLoop(
            int index,
            String name,
            @Nullable Runnable frameEndHook,
            Consumer<Throwable> errorHandler
    ) {
        this.index = index;
        this.name = Objects.requireNonNull(name, "name");
        this.frameEndHook = frameEndHook;
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
    }

    public int index() {
        return index;
    }

    public String name() {
        return name;
    }

    public void setFrameEndHook(@Nullable Runnable hook) {
        this.frameEndHook = hook;
    }

    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        ShardThread thread = new ShardThread(this, this::runLoop, name);
        this.worker = thread;
        thread.start();
    }

    @HotPath
    public boolean inEventLoop() {
        return Thread.currentThread() == worker;
    }

    @HotPath
    @Override
    public void execute(Runnable command) {
        Objects.requireNonNull(command, "command");
        if (!running.get()) {
            return;
        }
        queue.offer(command); // JCTools MPSC offer performs producer-index CAS (StoreLoad barrier before parked.get)
        if (parked.get() && parked.compareAndSet(true, false)) {
            ShardThread t = worker;
            if (t != null) {
                LockSupport.unpark(t);
            }
        }
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        ShardThread t = worker;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    public boolean awaitTermination(long timeout, TimeUnit unit) {
        ShardThread t = worker;
        if (t == null || !t.isAlive()) {
            return true;
        }
        try {
            t.join(Math.max(1L, unit.toMillis(timeout)));
            return !t.isAlive();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void runLoop() {
        try {
            while (running.get() || !queue.isEmpty()) {
                int processed = drainFrame();
                if (processed > 0) {
                    invokeFrameEndHook();
                } else if (running.get()) {
                    parkUntilWork();
                }
            }
            invokeFrameEndHook();
        } finally {
            running.set(false);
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
        if (queue.isEmpty() && running.get()) {
            LockSupport.park();
        }
        parked.set(false);
    }

    private void invokeFrameEndHook() {
        Runnable hook = this.frameEndHook;
        if (hook != null) {
            runTaskSafely(hook);
        }
    }

    private void runTaskSafely(Runnable task) {
        try {
            task.run();
        } catch (Throwable failure) {
            errorHandler.accept(failure);
            if (failure instanceof Error err) {
                throw err;
            }
        }
    }
}
