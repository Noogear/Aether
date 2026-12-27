package com.aether.core.loop;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.core.kernel.ResourceScope;
import com.aether.core.loop.ShardTicker.TickSlot;
import io.netty.util.internal.PlatformDependent;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Serial frame queue on borrowed host workers. Ownership lasts for one dispatch, including its flush.
 * A periodic callback can run the queue directly when idle. Busy shards merge pulses between frames.
 */
@ThreadSafe
public final class ShardedEventLoop implements Executor, AutoCloseable {
    private static final int TASKS_PER_FRAME = 256;
    private static final int FRAMES_PER_DISPATCH = 8;
    private static final ScopedValue<ShardedEventLoop> CURRENT = ScopedValue.newInstance();

    private enum State { IDLE, SCHEDULED, RUNNING, STOPPED }

    private final int index;
    private final ShardedEventLoopGroup.Scheduler scheduler;
    private final Consumer<Throwable> errorHandler;
    private final ShardTicker ticker;
    private final ResourceScope lifetime;
    private final Queue<Runnable> queue = PlatformDependent.newMpscQueue();
    private final AtomicInteger pending = new AtomicInteger();
    private final AtomicLong pulse = new AtomicLong();
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();
    private final ScopedValue.Carrier context = ScopedValue.where(CURRENT, this);
    private final Runnable dispatch = this::dispatch;
    private final Runnable frames = this::drainFrames;
    private final Consumer<Runnable> runner = this::runTask;
    private volatile @Nullable Runnable frameEndHook;
    private volatile boolean closed;
    private State state = State.IDLE;

    ShardedEventLoop(int index, int shardCount, ShardedEventLoopGroup.Scheduler scheduler, Consumer<Throwable> errorHandler) {
        this.index = index;
        this.scheduler = scheduler;
        this.errorHandler = errorHandler;
        this.lifetime = new ResourceScope(errorHandler);
        this.ticker = new ShardTicker(index, shardCount, scheduler, this::onPulse);
    }

    public int index() { return index; }
    public boolean isRunning() { return !closed; }
    public int registeredTickCount() { return ticker.count(); }
    void setFrameEndHook(Runnable hook) { frameEndHook = hook; }

    /** Current engine shard, independent of the worker type and restored on every exit. */
    @HotPath
    public static @Nullable ShardedEventLoop current() {
        return CURRENT.isBound() ? CURRENT.get() : null;
    }

    @HotPath
    public boolean inEventLoop() {
        return current() == this;
    }

    /** First run is staggered within the next period, then every periodTicks logical 50 ms pulses. */
    public Registration registerTick(int periodTicks, Runnable task) {
        var slot = new TickSlot(periodTicks, Objects.requireNonNull(task, "task"));
        if (closed) throw rejected();
        if (inEventLoop() && !ticker.ticking()) ticker.add(slot);
        else execute(() -> {
            if (!closed) ticker.add(slot);
        });
        return () -> {
            if (slot.cancelled) return;
            slot.cancelled = true;
            if (inEventLoop() && !ticker.ticking()) ticker.remove(slot);
            else dispose(() -> {
                if (!closed) ticker.remove(slot);
            });
        };
    }

    @Override
    @HotPath
    public void execute(Runnable command) {
        if (!tryExecute(command)) throw rejected();
    }

    /**
     * Reserve before publishing. Only the first command of a batch needs the dispatch gate.
     * The last frame cannot retire while a producer still owns a reservation.
     */
    @HotPath
    public boolean tryExecute(Runnable task) {
        return enqueue(task, false);
    }

    private boolean enqueue(Runnable task, boolean cleanup) {
        Objects.requireNonNull(task, "task");
        int n = pending.get();
        while (n != 0) {
            if (closed) return false;
            int observed = pending.compareAndExchange(n, n + 1);
            if (observed == n) {
                queue.offer(task);
                return true;
            }
            n = observed;
        }
        return startBatch(task, cleanup);
    }

    /** Roll back a published resource if dispatch fails or its initial shard work cannot finish. */
    public boolean tryStart(Runnable setup, Runnable rollback) {
        Objects.requireNonNull(setup, "setup");
        Objects.requireNonNull(rollback, "rollback");
        if (tryExecute(() -> {
            if (closed) {
                rollback.run();
                return;
            }
            try {
                setup.run();
            } catch (RuntimeException | Error failure) {
                rollback.run();
                throw failure;
            }
        })) return true;
        rollback.run();
        return false;
    }

    private boolean startBatch(Runnable task, boolean cleanup) {
        RejectedExecutionException rejection;
        synchronized (this) {
            if (closed) return false;
            try {
                if (state == State.IDLE) {
                    scheduler.runAsync(dispatch);
                    state = State.SCHEDULED;
                }
                pending.incrementAndGet();
                queue.offer(task);
                return true;
            } catch (RejectedExecutionException failure) {
                rejection = failure;
                // Only an idle shard can fail to start. Reserve it before another producer can publish.
                if (cleanup) state = State.RUNNING;
            }
        }
        if (cleanup) runDispatch(() -> {
            runTask(task);
            flushFrame();
        });
        errorHandler.accept(rejection);
        return cleanup;
    }

    /** Releases shard-owned resources after the final frame. Closing a registration releases it early. */
    public Registration onStop(Runnable release) {
        return lifetime.onClose(release);
    }

    /**
     * Serial cleanup cannot be discarded. An idle owner runs the cleanup frame on the releasing
     * thread if the host refuses dispatch. A stopped owner releases after its final flush.
     */
    public void dispose(Runnable cleanup) {
        if (!enqueue(cleanup, true)) stopped.whenComplete((ignored, failure) -> runTask(cleanup));
    }

    /** FIFO even on this shard. Only queued work can expire. A claimed mutation reports its actual outcome. */
    public <T> CompletableFuture<T> submit(Supplier<T> action, long timeout, TimeUnit unit) {
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(unit, "unit");
        var queued = new CompletableFuture<Void>();
        var result = new CompletableFuture<T>();
        if (!tryExecute(() -> {
            if (!queued.complete(null) || result.isDone()) return;
            try {
                result.complete(action.get());
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
                if (failure instanceof Error fatal) throw fatal;
            }
        })) return CompletableFuture.failedFuture(rejected());
        if (!queued.isDone()) queued.orTimeout(timeout, unit).exceptionally(failure -> {
            result.completeExceptionally(failure);
            return null;
        });
        return result;
    }

    private RejectedExecutionException rejected() {
        return new RejectedExecutionException("Engine shard " + index + " is unavailable");
    }

    private void onPulse(long id) {
        synchronized (this) {
            if (closed || !ticker.active(id)) return;
            pulse.set(id);
            if (state != State.IDLE) return;
            state = State.RUNNING;
        }
        runDispatch(frames);
    }

    private void dispatch() {
        synchronized (this) {
            if (state != State.SCHEDULED) return;
            state = State.RUNNING;
        }
        runDispatch(frames);
    }

    private void runDispatch(Runnable first) {
        try {
            context.run(first);
            while (handoff()) context.run(frames);
        } catch (RuntimeException | Error failure) {
            abort(failure);
            throw failure;
        }
    }

    /** A retiring worker finishes already accepted work when Paper stops accepting new callbacks. */
    private boolean handoff() {
        try {
            synchronized (this) {
                if (closed) {
                    if (pending.get() != 0) return true;
                    state = State.STOPPED;
                } else if (pending.get() != 0 || pulse.get() != 0) {
                    scheduler.runAsync(dispatch);
                    state = State.SCHEDULED;
                    return false;
                } else {
                    state = State.IDLE;
                    return false;
                }
            }
        } catch (RejectedExecutionException rejected) {
            closed = true;
            errorHandler.accept(rejected);
            return true;
        }
        ticker.clear();
        lifetime.close();
        stopped.complete(null);
        return false;
    }

    private void drainFrames() {
        for (int frame = 0; frame < FRAMES_PER_DISPATCH; frame++) {
            if (!runFrame()) return;
            if (pending.get() == 0 && pulse.get() == 0) return;
        }
    }

    private boolean runFrame() {
        int count = 0;
        boolean tick = false;
        try {
            Runnable task;
            while (count < TASKS_PER_FRAME && (task = queue.poll()) != null) {
                count++;
                runTask(task);
            }
            long id = pulse.get() == 0 ? 0 : pulse.getAndSet(0);
            tick = !closed && id != 0 && ticker.active(id);
            if (tick) tick = ticker.tick(runner);
            return count != 0 || tick;
        } finally {
            if (count != 0) pending.addAndGet(-count);
            if (count != 0 || tick) flushFrame();
        }
    }

    private void flushFrame() {
        Runnable hook = frameEndHook;
        if (hook != null) runTask(hook);
    }

    private void runTask(Runnable task) {
        try {
            task.run();
        } catch (Throwable failure) {
            errorHandler.accept(failure);
            if (failure instanceof Error fatal) throw fatal;
        }
    }

    private void abort(Throwable failure) {
        synchronized (this) {
            closed = true;
            state = State.STOPPED;
        }
        try {
            ticker.clear();
            lifetime.close();
        } finally {
            stopped.completeExceptionally(failure);
        }
    }

    /** Take back an outstanding callback if Paper cancelled it during plugin disable. */
    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            if (state == State.RUNNING) return;
            state = State.RUNNING;
        }
        runDispatch(frames);
    }

    /** Completion without exposing cancellation of the shard's lifecycle signal. */
    public CompletableFuture<Void> termination() {
        return stopped.copy();
    }
}
