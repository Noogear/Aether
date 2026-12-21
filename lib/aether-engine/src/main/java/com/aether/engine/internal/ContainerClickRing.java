package com.aether.engine.internal;

import com.aether.core.contract.HotPath;
import com.aether.core.contract.ThreadContracts.NettyThreadSafe;
import io.netty.util.AttributeKey;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lock-free 64-entry SPSC ring buffer attached per player Netty {@code Channel} carrying exact
 * {@code ServerboundContainerClickPacket#stateId()} values from Netty to {@code NativeContainerMenu}
 * for SparrowUI-grade 15-bit wrap-safe stale-click barriers with zero per-click allocation.
 */
@NettyThreadSafe
public final class ContainerClickRing {

    public static final AttributeKey<ContainerClickRing> CHANNEL_KEY =
            AttributeKey.valueOf("aether_container_click_ring");

    private static final int CAPACITY = 64;
    private static final int MASK = CAPACITY - 1;
    private static final int STATE_MASK = 0x7FFF;
    private static final int HALF_RANGE = 16_384;

    private final long[] ring = new long[CAPACITY];
    private final AtomicInteger writeSeq = new AtomicInteger();
    private int readSeq;

    /** Called exclusively on the player's Netty EventLoop thread (zero allocation). */
    @HotPath
    public void record(int containerId, int slotNum, int buttonNum, int stateId) {
        int seq = writeSeq.get();
        ring[seq & MASK] = pack(containerId, slotNum, buttonNum, stateId);
        writeSeq.lazySet(seq + 1);
    }

    /**
     * Called exclusively on the player's entity tick thread; scans forward to the next matching
     * {@code (containerId, slotNum, buttonNum)} click entry and returns its 15-bit {@code stateId},
     * or {@code -1} if unavailable.
     */
    @HotPath
    public int consumeStateId(int containerId, int slotNum, int buttonNum) {
        int available = writeSeq.get();
        if (available - readSeq > CAPACITY) {
            readSeq = available - CAPACITY;
        }
        long expectedHeader = packHeader(containerId, slotNum, buttonNum);
        for (int seq = readSeq; seq < available; seq++) {
            long entry = ring[seq & MASK];
            int latest = writeSeq.get();
            if (latest - seq > CAPACITY) {
                // Slot was overwritten mid-read under click flood; jump forward to valid window
                available = latest;
                seq = (latest - CAPACITY) - 1;
                readSeq = latest - CAPACITY;
                continue;
            }
            if ((entry & ~0xFFFFL) == expectedHeader) {
                readSeq = seq + 1;
                return (int) (entry & STATE_MASK);
            }
        }
        return -1;
    }

    /**
     * Exact 15-bit wrap-safe comparison: returns {@code true} when {@code clickStateId} precedes
     * {@code barrierStateId} (meaning the client clicked before seeing the structural slot update).
     */
    public static boolean isStale(int clickStateId, int barrierStateId) {
        if (clickStateId < 0 || barrierStateId < 0) {
            return false;
        }
        return ((clickStateId - barrierStateId) & STATE_MASK) >= HALF_RANGE;
    }

    private static long pack(int containerId, int slotNum, int buttonNum, int stateId) {
        return packHeader(containerId, slotNum, buttonNum) | (stateId & STATE_MASK);
    }

    private static long packHeader(int containerId, int slotNum, int buttonNum) {
        return ((containerId & 0xFFFFL) << 48)
                | ((slotNum & 0xFFFFL) << 32)
                | ((buttonNum & 0xFFFFL) << 16);
    }
}
