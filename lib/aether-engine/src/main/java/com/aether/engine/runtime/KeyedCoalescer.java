package com.aether.engine.runtime;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * First-class keyed coalescer / debouncer merging rapid burst updates per key into a single
 * delayed execution (e.g. chest/island persistence flushes, scoreboard or UI refreshes).
 * Automatically cancels all pending tasks on {@link #close()}.
 *
 * @param <K> coalescing key type
 */
@ThreadSafe
public final class KeyedCoalescer<K> implements AutoCloseable {

    /** One queued refresh per owner. The callback re-reads current state when its turn starts. */
    public static final class Refresh {
        private final AtomicReference<@Nullable Delivery> pending = new AtomicReference<>();

        public boolean pending() { return pending.get() != null; }
        public void cancel() { pending.set(null); }

        public boolean submit(Executor executor, Runnable update) {
            return submit((run, retired) -> executor.execute(run), update);
        }

        /** Release on retirement or rejection. An inline callback may already have queued its successor. */
        public boolean submit(BiConsumer<Runnable, Runnable> dispatch, Runnable update) {
            if (pending()) return false;
            var delivery = new Delivery(update);
            if (!pending.compareAndSet(null, delivery)) return false;
            try {
                dispatch.accept(delivery, delivery::release);
                return true;
            } catch (RuntimeException | Error failure) {
                delivery.release();
                throw failure;
            }
        }

        private final class Delivery implements Runnable {
            private final Runnable update;

            Delivery(Runnable update) { this.update = update; }
            boolean release() { return pending.compareAndSet(this, null); }
            @Override public void run() { if (release()) update.run(); }
        }
    }

    /** Rejects overlapping operations until the underlying future completes, including after client cancellation. */
    public static final class SingleFlight<K> {
        private final Set<K> active = ConcurrentHashMap.newKeySet();

        public boolean busy(K key) {
            return active.contains(key);
        }

        public <T> CompletableFuture<T> run(K key, Supplier<CompletableFuture<T>> operation) {
            if (!active.add(key)) return CompletableFuture.failedFuture(new IllegalStateException("Operation in progress"));
            try {
                CompletableFuture<T> result = operation.get();
                return result.whenComplete((value, error) -> active.remove(key)).copy();
            } catch (RuntimeException | Error ex) {
                active.remove(key);
                if (ex instanceof Error fatal) throw fatal;
                return CompletableFuture.failedFuture(ex);
            }
        }
    }

    /** Shares one in-flight read. A worker may claim a queued read without waiting for another I/O permit. */
    public static final class Loads<K, V> {
        private final ConcurrentHashMap<K, Read> pending = new ConcurrentHashMap<>();
        private final Executor executor;

        public Loads(Executor executor) { this.executor = Objects.requireNonNull(executor); }

        public CompletableFuture<V> async(K key, Supplier<V> work) {
            return start(key, work, null).result.copy();
        }

        /** Fire-and-forget cache warming. Only the initiating read reports a failure. */
        public void preload(K key, Supplier<V> work, Consumer<Throwable> failure) {
            start(key, work, Objects.requireNonNull(failure));
        }

        private Read start(K key, Supplier<V> work, @Nullable Consumer<Throwable> onFailure) {
            Read current = pending.get(key);
            if (current != null) return current;
            Read candidate = new Read(key, work);
            current = pending.putIfAbsent(key, candidate);
            if (current != null) return current;
            if (onFailure != null) candidate.result.whenComplete((value, error) -> {
                if (error != null) onFailure.accept(error);
            });
            try {
                executor.execute(candidate);
            } catch (RuntimeException | Error failure) {
                if (candidate.claimed.compareAndSet(false, true)) candidate.fail(failure);
                if (failure instanceof Error fatal) throw fatal;
            }
            return candidate;
        }

        /** For callers already on the backing I/O lane only. */
        public V claim(K key, Supplier<V> work) {
            Read read = pending.computeIfAbsent(key, k -> new Read(k, work));
            read.run();
            return read.result.join();
        }

        public void clear() { pending.clear(); }

        private final class Read implements Runnable {
            final K key;
            final Supplier<V> work;
            final AtomicBoolean claimed = new AtomicBoolean();
            final CompletableFuture<V> result = new CompletableFuture<>();

            Read(K key, Supplier<V> work) {
                this.key = key;
                this.work = work;
            }

            @Override public void run() {
                if (!claimed.compareAndSet(false, true)) return;
                try {
                    V value = work.get();
                    pending.remove(key, this);
                    result.complete(value);
                } catch (Throwable failure) {
                    fail(failure);
                    if (failure instanceof Error fatal) throw fatal;
                }
            }

            void fail(Throwable failure) {
                pending.remove(key, this);
                result.completeExceptionally(failure);
            }
        }
    }

    /** Starts asynchronous operations in arrival order per key, including across failures and caller cancellation. */
    public static final class Ordered<K> {
        private final java.util.Map<K, CompletableFuture<Void>> tails = new java.util.HashMap<>();

        public <T> CompletableFuture<T> submit(K key, Supplier<CompletableFuture<T>> operation) {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(operation, "operation");
            var admitted = new CompletableFuture<Void>();
            CompletableFuture<T> result;
            CompletableFuture<Void> tail;
            synchronized (tails) {
                var previous = tails.get(key);
                var ready = previous == null ? admitted : CompletableFuture.allOf(previous, admitted);
                result = ready.thenCompose(ignored -> operation.get());
                tail = result.handle((v, failure) -> null);
                tails.put(key, tail);
            }
            tail.thenRun(() -> {
                synchronized (tails) {
                    tails.remove(key, tail);
                }
            });
            // Start outside the lock. One completion chain can drain a long backlog without recursion.
            admitted.complete(null);
            return result.copy();
        }
    }

    /** Scheduling strategy determining whether bursts coalesce on leading or trailing edges. */
    public enum Mode {
        /** Fires once after {@code delayMs} from the first submission in a burst (keeps latest action). */
        COALESCE_LEADING,
        /** Resets the {@code delayMs} timer on every new submission until the burst settles (trailing debounce). */
        DEBOUNCE_TRAILING
    }

    /** Delayed execution backend returning a cancellable registration handle. */
    @FunctionalInterface
    public interface DelayScheduler {
        ResourceScope.Registration scheduleDelayed(long delayMs, Runnable task);
    }

    private static final class PendingSlot {
        volatile Runnable action;
        final AtomicReference<ResourceScope.@Nullable Registration> handle = new AtomicReference<>();

        PendingSlot(Runnable action) {
            this.action = action;
        }
    }

    private final long delayMs;
    private final Mode mode;
    private final DelayScheduler delayScheduler;
    private final ConcurrentHashMap<K, PendingSlot> pending = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public KeyedCoalescer(long delayMs, Mode mode, DelayScheduler delayScheduler) {
        if (delayMs < 1L) throw new IllegalArgumentException("delayMs must be >= 1: " + delayMs);
        this.delayMs = delayMs;
        this.mode = Objects.requireNonNull(mode, "mode");
        this.delayScheduler = Objects.requireNonNull(delayScheduler, "delayScheduler");
    }

    /** Submits or coalesces an {@code action} under {@code key}. */
    public void submit(K key, Runnable action) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(action, "action");
        if (closed) return;
        PendingSlot slot = new PendingSlot(action);
        PendingSlot current = pending.compute(key, (ignored, existing) -> {
            if (closed) return null;
            if (existing == null) return slot;
            if (mode == Mode.DEBOUNCE_TRAILING) {
                cancelHandle(existing);
                return slot;
            }
            existing.action = action;
            return existing;
        });
        if (current != slot) return;
        try {
            var reg = delayScheduler.scheduleDelayed(delayMs, () -> {
                if (pending.remove(key, slot) && !closed) slot.action.run();
            });
            slot.handle.set(reg);
            if (closed || pending.get(key) != slot) cancelHandle(slot);
        } catch (RuntimeException | Error failure) {
            pending.remove(key, slot);
            throw failure;
        }
    }

    /** Cancels any pending execution for {@code key}. */
    public boolean cancel(K key) {
        PendingSlot removed = pending.remove(Objects.requireNonNull(key, "key"));
        if (removed == null) return false;
        cancelHandle(removed);
        return true;
    }

    /** Immediately executes and clears all pending actions synchronously (useful on orderly shutdown). */
    public int flushAllNow() {
        List<Runnable> actions = new ArrayList<>(pending.size());
        for (K key : List.copyOf(pending.keySet())) {
            PendingSlot removed = pending.remove(key);
            if (removed != null) {
                cancelHandle(removed);
                actions.add(removed.action);
            }
        }
        for (int i = 0, n = actions.size(); i < n; i++) {
            actions.get(i).run();
        }
        return actions.size();
    }

    public int pendingCount() {
        return pending.size();
    }

    @Override
    public void close() {
        closed = true;
        for (PendingSlot slot : pending.values()) {
            cancelHandle(slot);
        }
        pending.clear();
    }

    private static void cancelHandle(PendingSlot slot) {
        ResourceScope.Registration reg = slot.handle.getAndSet(null);
        if (reg != null) reg.close();
    }
}
