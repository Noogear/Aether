package com.aether.core.loop;

import com.aether.core.kernel.ResourceScope.Registration;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;

/** Shared JDK 25 scheduler for headless tests and fixtures without a running Paper server. */
public enum TestShardScheduler implements ShardedEventLoopGroup.Scheduler {
    INSTANCE;

    @Override
    public void runAsync(Runnable task) {
        ForkJoinPool.commonPool().execute(task);
    }

    @Override
    public Registration runAsyncRepeating(long initialDelayMs, long periodMs, Runnable task) {
        var clock = ForkJoinPool.commonPool().scheduleAtFixedRate(task, initialDelayMs, periodMs, TimeUnit.MILLISECONDS);
        return () -> clock.cancel(false);
    }
}
