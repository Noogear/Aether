package com.aether.core.loop;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.core.contract.ZeroAlloc;
import com.aether.core.kernel.ResourceScope.Registration;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Routes keys to serial frame queues. The host scheduler owns every worker and clock.
 * Paper schedules independent callbacks but provides neither keyed ordering nor a frame boundary.
 */
@ThreadSafe
public final class ShardedEventLoopGroup implements AutoCloseable {

    /** Host async dispatch. Both methods must defer execution and reject unavailable scheduling. */
    public interface Scheduler {
        void runAsync(Runnable task);
        Registration runAsyncRepeating(long initialDelayMs, long periodMs, Runnable task);
    }

    private final ShardedEventLoop[] loops;
    private final int mask;

    public ShardedEventLoopGroup(Scheduler scheduler, int requestedShards, Consumer<Throwable> errorHandler) {
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(errorHandler, "errorHandler");
        if (requestedShards < 0 || requestedShards > 64) {
            throw new IllegalArgumentException("requestedShards must be in [0, 64] (0 = auto): " + requestedShards);
        }
        int target = requestedShards == 0
                ? Math.clamp(Runtime.getRuntime().availableProcessors() >>> 1, 2, 8) : requestedShards;
        int count = Integer.highestOneBit((target << 1) - 1);
        this.loops = new ShardedEventLoop[count];
        this.mask = count - 1;
        for (int i = 0; i < count; i++) {
            loops[i] = new ShardedEventLoop(i, count, scheduler, errorHandler);
        }
    }

    public int shardCount() {
        return loops.length;
    }

    /** Installs the single flush step shared by immediate work and periodic callbacks. */
    public void setFrameEndHook(Runnable hook) {
        Objects.requireNonNull(hook, "hook");
        for (ShardedEventLoop loop : loops) loop.setFrameEndHook(hook);
    }

    /** Returns the active logical shard only within this group's dispatch scope. */
    @HotPath
    @ZeroAlloc
    public @Nullable ShardedEventLoop currentShard() {
        ShardedEventLoop shard = ShardedEventLoop.current();
        return shard != null && shard.index() < loops.length && loops[shard.index()] == shard ? shard : null;
    }

    @HotPath
    @ZeroAlloc
    public ShardedEventLoop shardFor(UUID key) {
        return shardFor(key.getMostSignificantBits() ^ key.getLeastSignificantBits());
    }

    @HotPath
    @ZeroAlloc
    public ShardedEventLoop shardFor(long key) {
        int hash = Long.hashCode(key);
        return loops[(hash ^ (hash >>> 16)) & mask];
    }

    public void executeFor(UUID key, Runnable task) {
        shardFor(key).execute(task);
    }

    public void executeFor(long key, Runnable task) {
        shardFor(key).execute(task);
    }

    /** Registers a staggered task on the owner's shard, measured in 50 ms pulses. */
    public Registration registerTick(UUID key, int periodTicks, Runnable task) {
        return shardFor(key).registerTick(periodTicks, task);
    }

    public int[] tickCounts() {
        int[] counts = new int[loops.length];
        for (int i = 0; i < counts.length; i++) counts[i] = loops[i].registeredTickCount();
        return counts;
    }

    @Override
    public void close() {
        for (ShardedEventLoop loop : loops) loop.close();
    }

    /** Completes after every accepted command, final flush and timer cancellation. */
    public CompletableFuture<Void> termination() {
        var stopped = new CompletableFuture<?>[loops.length];
        for (int i = 0; i < loops.length; i++) stopped[i] = loops[i].termination();
        return CompletableFuture.allOf(stopped);
    }
}
