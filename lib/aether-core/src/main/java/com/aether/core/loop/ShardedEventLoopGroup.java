package com.aether.core.loop;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;
import com.aether.core.kernel.ResourceScope.Registration;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Power-of-two sharded event loop group providing O(1) deterministic routing by player UUID or packed long key.
 */
@ThreadSafe
public final class ShardedEventLoopGroup implements AutoCloseable {

    private final ShardedEventLoop[] loops;
    private final int mask;

    public ShardedEventLoopGroup(
            String prefix,
            int requestedWorkers,
            @Nullable Runnable frameEndHook,
            Consumer<Throwable> errorHandler
    ) {
        Objects.requireNonNull(prefix, "prefix");
        Objects.requireNonNull(errorHandler, "errorHandler");
        int count = nextPowerOfTwo(resolveWorkerCount(requestedWorkers));
        this.loops = new ShardedEventLoop[count];
        this.mask = count - 1;
        for (int i = 0; i < count; i++) {
            this.loops[i] = new ShardedEventLoop(
                    i, prefix + "-shard-" + i, frameEndHook, errorHandler, ShardedEventLoop.TICK_INTERVAL_NANOS
            );
        }
    }

    public void startAll() {
        for (ShardedEventLoop loop : loops) {
            loop.start();
        }
    }

    public int workerCount() {
        return loops.length;
    }

    public void setFrameEndHook(@Nullable Runnable hook) {
        for (ShardedEventLoop loop : loops) {
            loop.setFrameEndHook(hook);
        }
    }

    @HotPath
    @ZeroAlloc
    public boolean owns(@Nullable ShardedEventLoop candidate) {
        if (candidate == null) {
            return false;
        }
        int idx = candidate.index();
        return idx >= 0 && idx < loops.length && loops[idx] == candidate;
    }

    /** Returns the active {@link ShardedEventLoop} owned by this group for the current thread, or {@code null}. */
    @HotPath
    @ZeroAlloc
    public @Nullable ShardedEventLoop currentShard() {
        Thread current = Thread.currentThread();
        return current instanceof ShardedEventLoop.ShardThread shard && owns(shard.owner())
                ? shard.owner()
                : null;
    }

    @HotPath
    @ZeroAlloc
    public boolean isCurrentThreadOwned() {
        return currentShard() != null;
    }

    @HotPath
    @ZeroAlloc
    public ShardedEventLoop shardFor(UUID key) {
        long mixed = key.getMostSignificantBits() ^ key.getLeastSignificantBits();
        return shardFor(mixed);
    }

    @HotPath
    @ZeroAlloc
    public ShardedEventLoop shardFor(long key) {
        int hash = Long.hashCode(key);
        hash ^= (hash >>> 16);
        return loops[hash & mask];
    }

    public void executeFor(UUID key, Runnable task) {
        shardFor(key).execute(task);
    }

    public void executeFor(long key, Runnable task) {
        shardFor(key).execute(task);
    }

    /** Registers a periodic 20Hz task pinned to the deterministic shard for {@code key}. */
    public Registration registerTick(UUID key, Runnable task) {
        return shardFor(key).registerTick(task);
    }

    /** Registers a periodic 20Hz task pinned to the deterministic shard for packed {@code key}. */
    public Registration registerTick(long key, Runnable task) {
        return shardFor(key).registerTick(task);
    }

    @Override
    public void close() {
        for (ShardedEventLoop loop : loops) {
            loop.close();
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        for (ShardedEventLoop loop : loops) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            loop.awaitTermination(remaining, TimeUnit.NANOSECONDS);
        }
    }

    private static int resolveWorkerCount(int requested) {
        if (requested < 0 || requested > 64) {
            throw new IllegalArgumentException("requestedWorkers must be in [0, 64] (0 = auto): " + requested);
        }
        if (requested > 0) {
            return requested;
        }
        int cpus = Runtime.getRuntime().availableProcessors();
        return Math.max(2, Math.min(8, cpus >>> 1));
    }

    private static int nextPowerOfTwo(int value) {
        int v = value - 1;
        v |= v >>> 1;
        v |= v >>> 2;
        v |= v >>> 4;
        v |= v >>> 8;
        v |= v >>> 16;
        return v + 1;
    }

    public int[] tickCounts() {
        int[] counts = new int[loops.length];
        for (int i = 0; i < counts.length; i++) counts[i] = loops[i].registeredTickCount();
        return counts;
    }
}
