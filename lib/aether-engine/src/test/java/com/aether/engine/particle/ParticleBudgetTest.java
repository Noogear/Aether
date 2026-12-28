package com.aether.engine.particle;

import com.aether.engine.session.SessionRegistry;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link ParticleBudget} global and {@link SessionRegistry}-backed per-viewer caps,
 * 5-tier TPS load scaling, priority shedding, essential bypass, and monotonic bucket resets.
 */
final class ParticleBudgetTest {

    @Test
    void configAndInputsRejectInvalidValuesWithoutSelfClamping() {
        assertThrows(IllegalArgumentException.class, () -> new ParticleBudget.Config(0, 16, true));
        assertThrows(IllegalArgumentException.class, () -> new ParticleBudget.Config(16, 0, true));
        assertThrows(IllegalArgumentException.class, () -> new ParticleBudget.Config(1 << 24, 16, true));
        assertThrows(IllegalArgumentException.class, () -> new ParticleBudget.Config(16, 1 << 24, true));

        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ParticleBudget budget = new ParticleBudget(sessions)) {
            assertThrows(IllegalArgumentException.class, () -> budget.updateFromTps(-1.0D));
            assertThrows(IllegalArgumentException.class, () -> budget.updateFromTps(Double.NaN));
            assertThrows(IllegalArgumentException.class, () -> budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 0, 1, 1L));
            assertThrows(IllegalArgumentException.class, () -> budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 4, 5, 1L));
            assertThrows(IllegalArgumentException.class, () -> budget.tryReserveViewer(UUID.randomUUID(), ParticleBudget.Priority.NORMAL, 0, 1L));
        } finally {
            sessions.close();
        }
    }

    @Test
    void tpsThresholdsMapAcrossAllFiveLoadTiersAndShedLowerPriorities() {
        SessionRegistry sessions = SessionRegistry.forStandalone();
        try (ParticleBudget budget = new ParticleBudget(sessions, new ParticleBudget.Config(100, 20, true))) {
            budget.updateFromTps(20.0D);
            assertEquals(ParticleBudget.LoadTier.FULL, budget.tier());
            assertEquals(100, budget.effectiveGlobalCap());
            assertEquals(20, budget.effectiveViewerCap());

            budget.updateFromTps(18.5D);
            assertEquals(ParticleBudget.LoadTier.HIGH, budget.tier());
            assertEquals(85, budget.effectiveGlobalCap());

            budget.updateFromTps(16.5D);
            assertEquals(ParticleBudget.LoadTier.BALANCED, budget.tier());
            assertEquals(0, budget.reserveGlobal(ParticleBudget.Priority.DECORATIVE, 1, 1, 10L));
            assertTrue(budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 10, 1, 10L) > 0);

            budget.updateFromTps(14.0D);
            assertEquals(ParticleBudget.LoadTier.LOW, budget.tier());
            assertEquals(0, budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 1, 1, 11L));
            assertTrue(budget.reserveGlobal(ParticleBudget.Priority.IMPORTANT, 10, 1, 11L) > 0);

            budget.updateFromTps(10.0D);
            assertEquals(ParticleBudget.LoadTier.CRITICAL, budget.tier());
            assertEquals(0, budget.reserveGlobal(ParticleBudget.Priority.IMPORTANT, 1, 1, 12L));
            assertEquals(5, budget.reserveGlobal(ParticleBudget.Priority.ESSENTIAL, 5, 1, 12L));
        } finally {
            sessions.close();
        }
    }

    @Test
    void globalAndPerViewerCapsIsolateViewersGracefullyDegradeAndResetOnNextBucket() {
        SessionRegistry sessions = SessionRegistry.forStandalone();
        UUID viewerA = UUID.randomUUID();
        UUID viewerB = UUID.randomUUID();
        try (ParticleBudget budget = new ParticleBudget(sessions, new ParticleBudget.Config(10, 3, true))) {
            // Global partial degradation: 8 + 2 remaining grants 2 (since minPackets=2), then 0
            assertEquals(8, budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 8, 2, 100L));
            assertEquals(2, budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 5, 2, 100L));
            assertEquals(0, budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 1, 1, 100L));
            // Essential still bypasses exhausted global cap
            assertEquals(4, budget.reserveGlobal(ParticleBudget.Priority.ESSENTIAL, 4, 1, 100L));
            // Next monotonic bucket resets global cap cleanly
            assertEquals(6, budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 6, 1, 101L));

            // Per-viewer isolation: viewerA exhausting cap (3) does not affect viewerB
            assertTrue(budget.tryReserveViewer(viewerA, ParticleBudget.Priority.NORMAL, 2, 200L));
            assertTrue(budget.tryReserveViewer(viewerA, ParticleBudget.Priority.NORMAL, 1, 200L));
            assertFalse(budget.tryReserveViewer(viewerA, ParticleBudget.Priority.NORMAL, 1, 200L));
            assertTrue(budget.tryReserveViewer(viewerA, ParticleBudget.Priority.ESSENTIAL, 10, 200L));
            assertTrue(budget.tryReserveViewer(viewerB, ParticleBudget.Priority.NORMAL, 3, 200L));
            assertFalse(budget.tryReserveViewer(viewerB, ParticleBudget.Priority.NORMAL, 1, 200L));

            // Next bucket resets per-viewer quota
            assertTrue(budget.tryReserveViewer(viewerA, ParticleBudget.Priority.NORMAL, 3, 201L));

            // Unlimited config bypasses all limits
            budget.updateConfig(ParticleBudget.Config.UNLIMITED);
            assertEquals(1000, budget.reserveGlobal(ParticleBudget.Priority.DECORATIVE, 1000, 1, 201L));
            assertTrue(budget.tryReserveViewer(viewerA, ParticleBudget.Priority.DECORATIVE, 1000, 201L));
        } finally {
            sessions.close();
        }
    }

    @Test
    void refundGlobalRestoresUnusedPacketsHandlesNegativeBucketsAndAllowsPriorityFastCheck() {
        SessionRegistry sessions = SessionRegistry.forStandalone();
        UUID viewer = UUID.randomUUID();
        try (ParticleBudget budget = new ParticleBudget(sessions, new ParticleBudget.Config(10, 4, true))) {
            // Negative monotonic bucket indices (as System.nanoTime() can be negative) round-trip cleanly
            long negBucket = -180_000_000_000L;
            assertEquals(10, budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 10, 1, negBucket));
            assertEquals(0, budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 1, 1, negBucket));
            budget.refundGlobal(negBucket, 6);
            assertEquals(6, budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 8, 1, negBucket));

            // Stale bucket refund never touches a newer bucket's accounting
            long nextBucket = negBucket + 1L;
            assertEquals(10, budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 10, 1, nextBucket));
            budget.refundGlobal(negBucket, 5);
            assertEquals(0, budget.reserveGlobal(ParticleBudget.Priority.NORMAL, 1, 1, nextBucket));

            // Negative bucket also works identically on per-viewer packed AtomicLong
            assertTrue(budget.tryReserveViewer(viewer, ParticleBudget.Priority.NORMAL, 4, negBucket));
            assertFalse(budget.tryReserveViewer(viewer, ParticleBudget.Priority.NORMAL, 1, negBucket));
            assertTrue(budget.tryReserveViewer(viewer, ParticleBudget.Priority.NORMAL, 4, nextBucket));

            // allowsPriority side-effect-free pre-check mirrors LoadTier shedding
            budget.setTier(ParticleBudget.LoadTier.LOW);
            assertFalse(budget.allowsPriority(ParticleBudget.Priority.DECORATIVE));
            assertFalse(budget.allowsPriority(ParticleBudget.Priority.NORMAL));
            assertTrue(budget.allowsPriority(ParticleBudget.Priority.IMPORTANT));
            assertTrue(budget.allowsPriority(ParticleBudget.Priority.ESSENTIAL));

            assertThrows(IllegalArgumentException.class, () -> budget.refundGlobal(nextBucket, 0));
        } finally {
            sessions.close();
        }
    }

    @Test
    void exactViewerChargesCannotWrapOrPartiallyConsumeTheBucket() {
        var viewer = UUID.randomUUID();
        var priority = ParticleBudget.Priority.NORMAL;
        int cap = (1 << 24) - 1;
        try (var sessions = SessionRegistry.forStandalone();
             var budget = new ParticleBudget(sessions, new ParticleBudget.Config(cap, cap, true))) {
            assertEquals(cap, budget.reserveGlobal(priority, Integer.MAX_VALUE, 1, 7));
            assertEquals(0, budget.reserveGlobal(priority, 1, 1, 7));
            assertTrue(budget.tryReserveViewer(viewer, priority, cap - 1, 7));
            assertFalse(budget.tryReserveViewer(viewer, priority, Integer.MAX_VALUE, 7));
            assertTrue(budget.tryReserveViewer(viewer, priority, 1, 7));
            assertFalse(budget.tryReserveViewer(viewer, priority, 1, 7));
            budget.setTier(ParticleBudget.LoadTier.BALANCED);
            assertEquals(7, budget.reserveGlobal(priority, 10, 1, 8));
            assertEquals(9, budget.reserveGlobal(priority, 10, 9, 8));
        }
    }
}
