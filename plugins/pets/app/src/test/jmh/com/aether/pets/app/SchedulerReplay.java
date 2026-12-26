package com.aether.pets.app;

import com.aether.core.config.WeightedPool;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.core.loop.TestShardScheduler;
import com.aether.pets.app.action.ActionTriggers.ImpulseRule;

import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Measures the delay of accepted attacks while unrelated swings share the same four shards. */
public final class SchedulerReplay {
    private static final int ROUNDS = 160;
    private static final ImpulseRule RULE = new ImpulseRule(true, 0, 18, 30, false, -1, WeightedPool.EMPTY);

    private SchedulerReplay() {}

    public static void main(String[] args) throws InterruptedException {
        try (var loops = new ShardedEventLoopGroup(TestShardScheduler.INSTANCE, 4, error -> {
            throw new AssertionError(error);
        })) {
            run(loops, 100);
            run(loops, 10_000);
        }
    }

    private static void run(ShardedEventLoopGroup loops, int size) throws InterruptedException {
        var random = new Random(42);
        var owners = new UUID[size];
        for (int i = 0; i < size; i++) owners[i] = new UUID(random.nextLong(), random.nextLong());
        long[] late = new long[size * ROUNDS];
        long[] early = new long[size * ROUNDS];
        for (int round = -80; round < ROUNDS; round++) {
            if (round == 0) {
                // A dispatch may complete within one clock quantum. Zero is a valid measurement.
                Arrays.fill(late, -1);
                Arrays.fill(early, -1);
            }
            int offset = Math.max(round, 0) * size;
            boolean earlyFirst = (round & 1) == 0;
            burst(loops, owners, earlyFirst, earlyFirst ? early : late, offset);
            burst(loops, owners, !earlyFirst, earlyFirst ? late : early, offset);
        }
        report(size, "queued", late);
        report(size, "filtered", early);
    }

    private static void burst(ShardedEventLoopGroup loops, UUID[] owners, boolean early,
                              long[] delays, int offset) throws InterruptedException {
        int queued = 0;
        for (int i = 0; i < owners.length; i++) {
            boolean swing = i % 4 != 0;
            if (early && !RULE.acceptsAttack(swing)) continue;
            int index = offset + i;
            long submitted = swing ? 0 : System.nanoTime();
            loops.executeFor(owners[i], () -> {
                if (early || RULE.acceptsAttack(swing)) delays[index] = System.nanoTime() - submitted;
            });
            queued++;
        }
        if (queued != (early ? owners.length / 4 : owners.length)) throw new AssertionError(queued);
        var drained = new CountDownLatch(loops.shardCount());
        for (int i = 0; i < loops.shardCount(); i++) loops.executeFor(i, drained::countDown);
        if (!drained.await(5, TimeUnit.SECONDS)) throw new AssertionError("Shard stalled");
    }

    private static void report(int size, String policy, long[] delays) {
        int count = 0;
        for (int i = 0; i < delays.length; i++) {
            if ((i % 4 == 0) != (delays[i] >= 0)) throw new AssertionError("Unexpected result at " + i + " delay=" + delays[i]);
            if (delays[i] >= 0) delays[count++] = delays[i];
        }
        Arrays.sort(delays, 0, count);
        System.out.printf(Locale.ROOT, "REPLAY %d %s accepted=%d p50=%.3f p95=%.3f p99=%.3f us%n",
                size, policy, count, delays[count / 2] / 1e3, delays[count * 95 / 100] / 1e3,
                delays[count * 99 / 100] / 1e3);
    }
}
