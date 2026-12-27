package com.aether.gameplay.cooldown;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.ThreadSafe;
import com.aether.gameplay.economy.MoneyMath128;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.StampedLock;

/** One full-recovery timestamp per owner. Policy migration is exclusive to this charge key. */
@ThreadSafe
public final class Charges {
    /** A wait of AT_CAPACITY indicates that no owner was admitted. */
    public record Result(boolean acquired, int remaining, long nextNanos) {}

    record Plan(int limit, long period) {
        Plan(int limit, Duration period) {
            this(limit, period.toNanos());
        }

        Plan {
            if (limit < 1 || period <= 0 || period > CooldownStore.MAX_SPAN / limit) {
                throw new IllegalArgumentException("Invalid charge limit or recharge period");
            }
        }

        long horizon() { return limit * period; }

        int available(long debt) {
            return debt == 0 ? limit : limit - 1 - (int) ((debt - 1) / period);
        }

        Result result(boolean acquired, long debt) {
            return new Result(acquired, available(debt), 1 + (debt - 1) % period);
        }

        // Preserve available charges and the fraction remaining until the next recharge, rounding up.
        long convert(long debt, Plan next) {
            int missing = next.limit - available(debt);
            if (missing <= 0) return 0;
            long left = 1 + (debt - 1) % period;
            long first = MoneyMath128.multiplyDiv(left, next.period, period, MoneyMath128.Rounding.CEIL);
            return (missing - 1L) * next.period + first;
        }
    }

    private static final Result FULL = new Result(false, 0, Cooldown.AT_CAPACITY);
    private final CooldownStore store;
    private final int slot;
    private final StampedLock policy = new StampedLock();
    private volatile Plan plan;

    Charges(CooldownStore store, int slot, Plan plan) {
        this.store = store;
        this.slot = slot;
        this.plan = plan;
    }

    void requirePlan(Plan requested) {
        if (!plan.equals(requested)) throw new IllegalArgumentException("Use reconfigure to migrate an existing charge key");
    }

    /** A reload operation. Fully recovered owners start full under the new policy. */
    public void reconfigure(int capacity, Duration period) {
        var next = new Plan(capacity, period);
        long stamp = policy.writeLock();
        try {
            if (plan.equals(next)) return;
            store.migrate(slot, plan, next);
            plan = next;
        } finally {
            policy.unlockWrite(stamp);
        }
    }

    @HotPath
    public int available(UUID owner) {
        long stamp = policy.tryOptimisticRead();
        int count = read(owner);
        if (policy.validate(stamp)) return count;
        stamp = policy.readLock();
        try {
            return read(owner);
        } finally {
            policy.unlockRead(stamp);
        }
    }

    private int read(UUID owner) {
        return plan.available(store.remaining(owner, slot));
    }

    public Result consume(UUID owner) {
        long stamp = policy.readLock();
        try {
            return consume(owner, plan);
        } finally {
            policy.unlockRead(stamp);
        }
    }

    private Result consume(UUID owner, Plan current) {
        var row = store.find(owner);
        int index = Deadlines.index(slot);
        for (;;) {
            var page = row == null ? null : row.page(slot);
            if (page != null) {
                long fullAt = page.get(index);
                long now = store.now();
                long debt = Math.max(0, fullAt - now);
                if (debt > current.horizon() - current.period) return current.result(false, debt);
                long next = debt + current.period;
                if (row.until - now >= next) {
                    if (page.compareAndSet(index, fullAt, now + next)) return current.result(true, next);
                    continue;
                }
            }
            row = store.reserve(owner, slot, current.horizon());
            if (row == null) return FULL;
        }
    }

    public void reset(UUID owner) {
        long stamp = policy.readLock();
        try {
            var row = store.find(owner);
            var page = row == null ? null : row.page(slot);
            if (page != null) page.set(Deadlines.index(slot), store.now());
        } finally {
            policy.unlockRead(stamp);
        }
    }
}
