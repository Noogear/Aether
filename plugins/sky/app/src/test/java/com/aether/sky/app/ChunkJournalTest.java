package com.aether.sky.app;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.junit.jupiter.api.Test;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ChunkJournalTest {
    @Test
    void rejectedMarksCanRetryAndQueuedBlocksAreNotDurableUntilCommit() {
        var seen = new ChunkJournal.FastDirty(1);
        var accepted = new AtomicInteger();
        assertThrows(RejectedExecutionException.class, () ->
                seen.enqueue(2, 123L, () -> { throw new RejectedExecutionException(); }));
        seen.enqueue(2, 123L, accepted::incrementAndGet);
        seen.enqueue(2, 123L, accepted::incrementAndGet);
        assertEquals(1, accepted.get());
        assertFalse(seen.contains(2, 123L, false));
        var keys = LongOpenHashSet.of(123L, 456L);
        seen.confirm(2, keys, true);
        assertTrue(seen.contains(2, 123L, true));
        assertFalse(seen.contains(2, 123L, false));
        seen.confirm(2, keys, false);
        keys.clear();
        assertTrue(seen.contains(2, 456L, false));
        seen.enqueue(2, 123L, accepted::incrementAndGet);
        assertEquals(1, accepted.get());
    }
}
