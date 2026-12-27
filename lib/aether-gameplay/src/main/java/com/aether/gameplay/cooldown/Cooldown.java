package com.aether.gameplay.cooldown;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Prebound server-lifetime key. Uses monotonic nanoseconds unless explicitly in seconds. */
@ThreadSafe
public final class Cooldown {
    /** A new owner could not be admitted without losing an active deadline. */
    public static final long AT_CAPACITY = -1L;
    private final CooldownStore store;
    private final int slot;

    Cooldown(CooldownStore store, int slot) {
        this.store = store;
        this.slot = slot;
    }

    @HotPath
    public long remainingNanos(UUID owner) {
        return store.remaining(owner, slot);
    }

    @HotPath
    public boolean tryAcquire(UUID owner, long durationNanos) {
        return acquireOrRemaining(owner, durationNanos) == 0;
    }

    /** Returns zero, the wait rounded up in seconds, or AT_CAPACITY for a rejected owner. */
    public long acquireOrRemainingSeconds(UUID owner, int seconds) {
        long wait = acquireOrRemaining(owner, TimeUnit.SECONDS.toNanos(seconds));
        return wait <= 0 ? wait : Math.ceilDiv(wait, TimeUnit.SECONDS.toNanos(1));
    }

    @HotPath
    long acquireOrRemaining(UUID owner, long durationNanos) {
        checkDuration(durationNanos);
        if (durationNanos == 0) return 0;
        var row = store.find(owner);
        int index = Deadlines.index(slot);
        for (;;) {
            var page = row == null ? null : row.page(slot);
            if (page != null) {
                long deadline = page.get(index);
                long now = store.now();
                if (deadline - now > 0) return deadline - now;
                if (row.until - now >= durationNanos) {
                    if (page.compareAndSet(index, deadline, now + durationNanos)) return 0;
                    continue;
                }
            }
            row = store.reserve(owner, slot, durationNanos);
            if (row == null) return AT_CAPACITY;
        }
    }

    public void reset(UUID owner) {
        var row = store.find(owner);
        var page = row == null ? null : row.page(slot);
        if (page != null) page.set(Deadlines.index(slot), store.now());
    }

    static void checkDuration(long duration) {
        if (duration < 0 || duration > CooldownStore.MAX_SPAN) {
            throw new IllegalArgumentException("Out of range cooldown duration: " + duration);
        }
    }
}
