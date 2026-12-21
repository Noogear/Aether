package com.aether.engine.ui.menu;

import com.aether.core.contract.ThreadContracts.TickThreadOnly;
import com.aether.engine.internal.ContainerClickRing;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Package-private click guard state for {@link NativeContainerMenu}: exact 15-bit Netty {@code stateId}
 * per-slot structural barriers, click rate throttling, and async slot-lock flags.
 */
@TickThreadOnly
final class NativeMenuState {

    enum ClickDecision { ALLOW, THROTTLED_OR_LOCKED, STALE_STRUCTURE }

    private final int[] structureBarriers;
    private final boolean[] pendingBarriers;
    private final long[] slotGenerations;
    private final boolean[] guardedSlots;
    private final long clickThrottleNanos;
    private final @Nullable ContainerClickRing clickRing;
    private boolean anyPendingBarrier;
    private long lastButtonClickNanos;

    NativeMenuState(int managedSize, long clickThrottleNanos, @Nullable ContainerClickRing clickRing) {
        this.structureBarriers = new int[managedSize];
        Arrays.fill(this.structureBarriers, -1);
        this.pendingBarriers = new boolean[managedSize];
        this.slotGenerations = new long[managedSize];
        this.guardedSlots = new boolean[managedSize];
        this.clickThrottleNanos = clickThrottleNanos;
        this.clickRing = clickRing;
    }

    void markSlotStructureChanged(int slot) {
        pendingBarriers[slot] = true;
        anyPendingBarrier = true;
        slotGenerations[slot]++;
    }

    boolean hasPendingBarriers() { return anyPendingBarrier; }

    long slotGeneration(int slot) { return slotGenerations[slot]; }

    void stampPendingBarriers(int currentStateId) {
        if (!anyPendingBarrier) return;
        anyPendingBarrier = false;
        for (int i = 0; i < pendingBarriers.length; i++) {
            if (pendingBarriers[i]) {
                structureBarriers[i] = currentStateId;
                pendingBarriers[i] = false;
            }
        }
    }

    boolean tryLockSlot(int slot) {
        if (guardedSlots[slot]) return false;
        guardedSlots[slot] = true;
        return true;
    }

    void unlockSlot(int slot) { guardedSlots[slot] = false; }

    boolean allowThrottledClick() {
        long now = System.nanoTime();
        if (clickThrottleNanos > 0L && (now - lastButtonClickNanos) < clickThrottleNanos) return false;
        lastButtonClickNanos = now;
        return true;
    }

    ClickDecision evaluateButtonClick(int containerId, int slotId, int button) {
        int clickState = clickRing != null ? clickRing.consumeStateId(containerId, slotId, button) : -1;
        if (pendingBarriers[slotId] || ContainerClickRing.isStale(clickState, structureBarriers[slotId])) {
            return ClickDecision.STALE_STRUCTURE;
        }
        if (guardedSlots[slotId]) return ClickDecision.THROTTLED_OR_LOCKED;
        return allowThrottledClick() ? ClickDecision.ALLOW : ClickDecision.THROTTLED_OR_LOCKED;
    }
}
