package com.aether.engine.runtime;

import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.kernel.ResourceScope;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * First-class keyed coalescer / debouncer merging rapid burst updates per key into a single
 * delayed execution (e.g. chest/island persistence flushes, scoreboard or UI refreshes).
 * Automatically cancels all pending tasks on {@link #close()}.
 *
 * @param <K> coalescing key type
 */
@ThreadSafe
public final class KeyedCoalescer<K> implements AutoCloseable {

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
        volatile long generation;
        final AtomicReference<ResourceScope.@Nullable Registration> handle = new AtomicReference<>();

        PendingSlot(Runnable action, long generation) {
            this.action = action;
            this.generation = generation;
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
        PendingSlot[] toSchedule = new PendingSlot[1];
        long[] expectedGen = new long[1];
        pending.compute(key, (ignored, existing) -> {
            if (closed) return null;
            if (existing == null) {
                PendingSlot created = new PendingSlot(action, 1L);
                toSchedule[0] = created;
                expectedGen[0] = 1L;
                return created;
            }
            existing.action = action;
            if (mode == Mode.DEBOUNCE_TRAILING) {
                cancelHandle(existing);
                existing.generation++;
                toSchedule[0] = existing;
                expectedGen[0] = existing.generation;
            }
            return existing;
        });
        if (toSchedule[0] != null) {
            scheduleSlot(key, toSchedule[0], expectedGen[0]);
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

    private void scheduleSlot(K key, PendingSlot slot, long expectedGen) {
        ResourceScope.Registration reg = delayScheduler.scheduleDelayed(delayMs, () -> fireSlot(key, slot, expectedGen));
        ResourceScope.Registration prev = slot.handle.getAndSet(reg);
        if (prev != null) prev.close();
        if ((closed || slot.generation != expectedGen || pending.get(key) != slot)
                && slot.handle.compareAndSet(reg, null)) {
            reg.close();
        }
    }

    private void fireSlot(K key, PendingSlot slot, long expectedGen) {
        Runnable[] actionToRun = new Runnable[1];
        pending.computeIfPresent(key, (ignored, current) -> {
            if (current != slot || current.generation != expectedGen || closed) {
                return current;
            }
            actionToRun[0] = current.action;
            return null;
        });
        if (actionToRun[0] != null) {
            actionToRun[0].run();
        }
    }

    private static void cancelHandle(PendingSlot slot) {
        ResourceScope.Registration reg = slot.handle.getAndSet(null);
        if (reg != null) reg.close();
    }
}
