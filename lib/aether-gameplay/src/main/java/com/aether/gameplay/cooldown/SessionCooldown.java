package com.aether.gameplay.cooldown;

import com.aether.core.contract.ThreadContracts.ThreadSafe;

import java.util.concurrent.atomic.AtomicLong;

/** A single deadline owned by a session slot. Never keep a reference across detach. */
@ThreadSafe
public final class SessionCooldown {
    private final AtomicLong deadline = new AtomicLong(System.nanoTime());

    public boolean tryAcquire(long durationNanos) {
        Cooldown.checkDuration(durationNanos);
        if (durationNanos == 0) return true;
        for (;;) {
            long previous = deadline.get();
            long now = System.nanoTime();
            if (previous - now > 0) return false;
            if (deadline.compareAndSet(previous, now + durationNanos)) return true;
        }
    }

    public void set(long durationNanos) {
        Cooldown.checkDuration(durationNanos);
        deadline.set(System.nanoTime() + durationNanos);
    }

    public boolean active() {
        return deadline.get() - System.nanoTime() > 0;
    }
}
