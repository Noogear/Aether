package com.aether.core.loop;

import com.aether.core.kernel.ResourceScope.Registration;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/** One 50 ms clock per active shard. Only the due phase of each subscribed period is visited. */
final class ShardTicker {
    private static final long PERIOD_MS = 50;

    static final class TickSlot {
        final int period;
        final Runnable task;
        volatile boolean cancelled;
        private @Nullable Cycle cycle;
        private int phase;
        private int index;

        TickSlot(int period, Runnable task) {
            if (period < 1) throw new IllegalArgumentException("periodTicks must be positive");
            this.period = period;
            this.task = task;
        }
    }

    /** Sparse phases avoid allocating a full period for infrequent tasks. */
    private static final class Cycle {
        final int period;
        final Int2ObjectOpenHashMap<ArrayList<TickSlot>> phases = new Int2ObjectOpenHashMap<>();
        int nextPhase;
        int cursor;

        Cycle(int period, int firstPhase) {
            this.period = period;
            this.nextPhase = firstPhase;
        }

        void add(TickSlot slot) {
            slot.cycle = this;
            slot.phase = nextPhase;
            if (++nextPhase == period) nextPhase = 0;
            var bucket = phases.get(slot.phase);
            if (bucket == null) {
                bucket = new ArrayList<>();
                phases.put(slot.phase, bucket);
            }
            slot.index = bucket.size();
            bucket.add(slot);
        }

        void remove(TickSlot slot) {
            var bucket = phases.get(slot.phase);
            var last = bucket.removeLast();
            if (last != slot) {
                last.index = slot.index;
                bucket.set(slot.index, last);
            }
            slot.cycle = null;
            if (bucket.isEmpty()) phases.remove(slot.phase);
        }

        boolean advance(Consumer<Runnable> runner) {
            var bucket = phases.get(cursor);
            if (++cursor == period) cursor = 0;
            if (bucket == null) return false;
            for (int i = 0; i < bucket.size(); i++) {
                TickSlot slot = bucket.get(i);
                if (!slot.cancelled) runner.accept(slot.task);
            }
            return true;
        }
    }

    private final ShardedEventLoopGroup.Scheduler scheduler;
    private final int shardIndex, shardCount;
    private final LongConsumer signal;
    private final ArrayList<Cycle> cycles = new ArrayList<>();
    private volatile int count;
    private volatile long generation;
    private @Nullable Registration clock;
    private boolean ticking;

    ShardTicker(int shardIndex, int shardCount, ShardedEventLoopGroup.Scheduler scheduler, LongConsumer signal) {
        this.shardIndex = shardIndex;
        this.shardCount = shardCount;
        this.scheduler = scheduler;
        this.signal = signal;
    }

    int count() {
        return count;
    }

    boolean active(long id) {
        return id == generation && count != 0;
    }

    boolean ticking() {
        return ticking;
    }

    void add(TickSlot slot) {
        if (slot.cancelled) return;
        if (count == 0) {
            long id = ++generation;
            clock = scheduler.runAsyncRepeating(PERIOD_MS, PERIOD_MS, () -> signal.accept(id));
        }
        cycle(slot.period).add(slot);
        count++;
    }

    private Cycle cycle(int period) {
        for (int i = 0; i < cycles.size(); i++) {
            Cycle cycle = cycles.get(i);
            if (cycle.period == period) return cycle;
        }
        var cycle = new Cycle(period, (int) ((long) period * shardIndex / shardCount));
        cycles.add(cycle);
        return cycle;
    }

    void remove(TickSlot slot) {
        Cycle cycle = slot.cycle;
        if (cycle == null) return;
        cycle.remove(slot);
        if (cycle.phases.isEmpty()) cycles.remove(cycle);
        if (--count == 0) stopClock();
    }

    boolean tick(Consumer<Runnable> runner) {
        ticking = true;
        boolean ran = false;
        try {
            for (int i = 0; i < cycles.size(); i++) ran |= cycles.get(i).advance(runner);
            return ran;
        } finally {
            ticking = false;
        }
    }

    void clear() {
        for (var cycle : cycles) cycle.phases.clear();
        cycles.clear();
        count = 0;
        stopClock();
    }

    private void stopClock() {
        Registration handle = clock;
        clock = null;
        if (handle != null) handle.close();
    }
}
