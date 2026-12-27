package com.aether.core.loop;

import com.aether.core.kernel.ResourceScope.Registration;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;

/** Deterministic host for testing serial dispatch, clock phases and host rejection. */
public final class ManualShardScheduler implements ShardedEventLoopGroup.Scheduler {
    private final Queue<Runnable> callbacks = new ConcurrentLinkedQueue<>();
    private final List<Runnable> clocks = new ArrayList<>();
    private int starts;
    public boolean reject;
    public boolean rejectClock;

    @Override public void runAsync(Runnable task) {
        if (reject) throw new RejectedExecutionException("Host refused dispatch");
        callbacks.add(task);
    }

    @Override public Registration runAsyncRepeating(long delay, long period, Runnable task) {
        if (rejectClock) throw new RejectedExecutionException("Host refused clock");
        if (delay != 50 || period != 50) throw new AssertionError("Unexpected shard clock");
        clocks.add(task);
        starts++;
        return () -> clocks.remove(task);
    }

    public int pending() { return callbacks.size(); }
    public int activeClocks() { return clocks.size(); }
    public int clockStarts() { return starts; }
    public Runnable onlyClock() {
        if (clocks.size() != 1) throw new AssertionError("Expected one active clock");
        return clocks.getFirst();
    }

    public void pulse() {
        for (Runnable clock : List.copyOf(clocks)) clock.run();
    }

    public void dispatch() {
        var before = ShardedEventLoop.current();
        callbacks.remove().run();
        if (ShardedEventLoop.current() != before) throw new AssertionError("Leaked shard context");
    }

    public void drain() {
        while (!callbacks.isEmpty()) dispatch();
    }
}
