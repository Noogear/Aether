package com.aether.core.loop;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Package-private single-threaded fixed-rate ticker owned exclusively by a {@link ShardedEventLoop}.
 * Backed by a compact array supporting O(1) swap-with-last removal, deferred compaction during active
 * iteration, and drift-clamped 20Hz scheduling.
 */
final class ShardTicker {

    private static final int INITIAL_CAPACITY = 16;
    private static final int MAX_CATCHUP_MULTIPLIER = 5;

    static final class TickSlot {
        final Runnable task;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        int index = -1;

        TickSlot(Runnable task) {
            this.task = task;
        }
    }

    private final long tickIntervalNanos;
    private final long maxCatchupLagNanos;
    private TickSlot[] slots = new TickSlot[INITIAL_CAPACITY];
    private int count;
    private volatile int publishedCount;
    private long nextTickNanos;
    private boolean ticking;
    private boolean pendingCompaction;

    ShardTicker(long tickIntervalNanos) {
        if (tickIntervalNanos < 1_000_000L) {
            throw new IllegalArgumentException("tickIntervalNanos must be >= 1_000_000: " + tickIntervalNanos);
        }
        this.tickIntervalNanos = tickIntervalNanos;
        this.maxCatchupLagNanos = this.tickIntervalNanos * MAX_CATCHUP_MULTIPLIER;
    }

    int publishedCount() {
        return publishedCount;
    }

    boolean isEmpty() {
        return count == 0;
    }

    boolean isTicking() {
        return ticking;
    }

    void requestCompaction() {
        this.pendingCompaction = true;
    }

    long remainingNanos() {
        return nextTickNanos - System.nanoTime();
    }

    void add(TickSlot slot) {
        if (slot.cancelled.get() || slot.index >= 0) return;
        if (count == slots.length) {
            slots = Arrays.copyOf(slots, slots.length << 1);
        }
        slot.index = count;
        slots[count++] = slot;
        publishedCount = count;
        if (count == 1) {
            nextTickNanos = System.nanoTime() + tickIntervalNanos;
        }
    }

    void remove(TickSlot slot) {
        int idx = slot.index;
        if (idx < 0 || idx >= count || slots[idx] != slot) return;
        int lastIdx = --count;
        TickSlot moved = slots[lastIdx];
        slots[lastIdx] = null;
        if (idx != lastIdx) {
            slots[idx] = moved;
            moved.index = idx;
        }
        slot.index = -1;
        publishedCount = count;
    }

    boolean runDue(Consumer<Runnable> runner) {
        if (count == 0) return false;
        long now = System.nanoTime();
        if (now - nextTickNanos < 0L) return false;
        long next = nextTickNanos + tickIntervalNanos;
        nextTickNanos = (now - next > maxCatchupLagNanos) ? (now + tickIntervalNanos) : next;
        int limit = count;
        ticking = true;
        try {
            for (int i = 0; i < limit; i++) {
                TickSlot slot = slots[i];
                if (slot.cancelled.get()) {
                    pendingCompaction = true;
                } else {
                    runner.accept(slot.task);
                }
            }
        } finally {
            ticking = false;
            if (pendingCompaction) compactCancelled();
        }
        return true;
    }

    void clear() {
        Arrays.fill(slots, 0, count, null);
        count = 0;
        publishedCount = 0;
    }

    private void compactCancelled() {
        pendingCompaction = false;
        int i = 0;
        while (i < count) {
            TickSlot slot = slots[i];
            if (slot.cancelled.get()) remove(slot);
            else i++;
        }
    }
}
