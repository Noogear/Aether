package com.aether.gameplay.cooldown;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.LongSupplier;

/** Pages are never moved or removed while this owner is live, including during registration. */
final class Deadlines {
    private static final int WIDTH = 16;
    private final AtomicLongArray first;
    private volatile AtomicLongArray @Nullable [] extra;
    volatile long until;

    Deadlines(long now) {
        first = emptyPage(now);
        until = now;
    }

    private static AtomicLongArray emptyPage(long now) {
        var page = new AtomicLongArray(WIDTH);
        // nanoTime is signed. A zero-filled array could denote future deadlines.
        for (int i = 0; i < WIDTH; i++) page.setPlain(i, now);
        return page;
    }

    static int index(int slot) { return slot % WIDTH; }

    @Nullable AtomicLongArray page(int slot) {
        if (slot < WIDTH) return first;
        var pages = extra;
        int i = slot / WIDTH - 1;
        return pages == null || i >= pages.length ? null : pages[i];
    }

    long remaining(int slot, LongSupplier clock) {
        var page = page(slot);
        return page == null ? 0L : Math.max(0L, page.get(index(slot)) - clock.getAsLong());
    }

    // Only called from an owner remap. Published pages keep the same CAS locations.
    void reserve(int slot, long now, long span) {
        if (page(slot) == null) {
            int size = slot / WIDTH;
            var pages = extra;
            var updated = pages == null ? new AtomicLongArray[size] : Arrays.copyOf(pages, Math.max(size, pages.length));
            updated[size - 1] = emptyPage(now);
            extra = updated;
        }
        if (until - now < span) until = now + span;
    }
}
