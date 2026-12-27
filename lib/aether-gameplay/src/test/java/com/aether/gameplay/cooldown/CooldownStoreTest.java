package com.aether.gameplay.cooldown;

import com.aether.engine.session.SessionRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

final class CooldownStoreTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long HOUR = TimeUnit.HOURS.toNanos(1);
    private final UUID id = UUID.randomUUID();
    private final AtomicLong clock = new AtomicLong(-3 * SECOND);
    private final CooldownStore store = new CooldownStore(16, clock::get);

    @Test void signedClocksLongTimersAndStableBindings() {
        var heal = store.timer("skills:heal");
        assertSame(heal, store.timer("skills:heal"));
        assertEquals(0, heal.remainingNanos(id));
        assertTrue(heal.tryAcquire(id, 2500000000L));
        assertFalse(heal.tryAcquire(id, SECOND));
        assertTrue(heal.tryAcquire(id, 0));
        assertThrows(IllegalArgumentException.class, () -> heal.tryAcquire(id, -1));
        clock.addAndGet(1200000000L);
        assertEquals(1300000000L, heal.acquireOrRemaining(id, SECOND));
        clock.addAndGet(1300000000L);
        assertTrue(heal.tryAcquire(id, SECOND));
        heal.reset(id);
        assertEquals(0, heal.remainingNanos(id));
        var daily = store.timer("kits:daily");
        assertTrue(daily.tryAcquire(id, 6 * HOUR));
        clock.addAndGet(2 * HOUR);
        assertEquals(4 * HOUR, daily.remainingNanos(id));
        clock.addAndGet(4 * HOUR - 1);
        assertEquals(1, daily.remainingNanos(id));
        clock.incrementAndGet();
        assertTrue(daily.tryAcquire(id, HOUR));
    }

    @Test void liveDecisionsReadTheClockOnceAndNeverWaitForStorageMaintenance() {
        var reads = new AtomicLong();
        var limited = new CooldownStore(1, () -> {
            reads.incrementAndGet();
            return clock.get();
        });
        var skill = limited.timer("skill");
        var dash = limited.charges("dash", 2, Duration.ofSeconds(1));
        assertTrue(skill.tryAcquire(id, SECOND));
        assertTrue(dash.consume(id).acquired());
        reads.set(0);
        assertEquals(SECOND, skill.remainingNanos(id));
        assertFalse(skill.tryAcquire(id, SECOND));
        assertEquals(1, dash.available(id));
        clock.addAndGet(SECOND);
        assertTrue(skill.tryAcquire(id, SECOND));
        assertEquals(4, reads.get());

        clock.addAndGet(6 * HOUR);
        assertEquals(0, skill.remainingNanos(id));
        assertEquals(2, dash.available(id));
        assertTrue(skill.tryAcquire(id, HOUR));
        assertEquals(HOUR, skill.remainingNanos(id));
        assertEquals(Cooldown.AT_CAPACITY, skill.acquireOrRemaining(UUID.randomUUID(), SECOND));
        clock.addAndGet(2 * HOUR);
        assertTrue(skill.tryAcquire(UUID.randomUUID(), SECOND));
    }

    @Test void secondsFeedbackDistinguishesRoundingDisabledAndCapacity() {
        var limited = new CooldownStore(1, clock::get);
        var rename = limited.timer("pets:rename");
        var other = UUID.randomUUID();
        assertEquals(0, rename.acquireOrRemainingSeconds(id, 3));
        clock.addAndGet(SECOND - 1);
        assertEquals(3, rename.acquireOrRemainingSeconds(id, 3));
        clock.incrementAndGet();
        assertEquals(2, rename.acquireOrRemainingSeconds(id, 3));
        assertEquals(0, rename.acquireOrRemainingSeconds(other, 0));
        assertEquals(Cooldown.AT_CAPACITY, rename.acquireOrRemainingSeconds(other, 3));
        var dash = limited.charges("dash", 2, Duration.ofSeconds(2));
        assertEquals(new Charges.Result(false, 0, Cooldown.AT_CAPACITY), dash.consume(other));
        assertTrue(dash.consume(id).acquired());
        assertEquals(2 * SECOND, rename.remainingNanos(id));
        clock.addAndGet(HOUR);
        assertEquals(0, rename.acquireOrRemainingSeconds(other, 3));
    }

    @Test void activeOwnersNeverLoseTheirSlotUnderCapacityPressure() {
        var timer = store.timer("guard:warp");
        for (int i = 0; i < 256; i++) {
            assertEquals(i < 16 ? 0 : Cooldown.AT_CAPACITY, timer.acquireOrRemaining(new UUID(0, i), 6 * HOUR));
        }
        for (int i = 0; i < 16; i++) assertEquals(6 * HOUR, timer.remainingNanos(new UUID(0, i)));
        assertTrue(store.timer("second").tryAcquire(new UUID(0, 0), 8 * HOUR));
        clock.addAndGet(7 * HOUR);
        assertEquals(HOUR, store.timer("second").remainingNanos(new UUID(0, 0)));
        for (int i = 1; i <= 16; i++) assertEquals(i < 16, timer.tryAcquire(new UUID(1, i), HOUR));
    }

    @Test void addingPagesPreservesExistingDeadlinesAndDoesNotSweepRenewals() {
        var keys = IntStream.range(0, 83).mapToObj(n -> store.timer("test:key_" + n)).toList();
        for (int n : new int[]{82, 0, 33, 16, 64, 17}) {
            assertTrue(keys.get(n).tryAcquire(id, SECOND));
        }
        clock.addAndGet(SECOND);
        assertTrue(keys.getFirst().tryAcquire(id, HOUR));
        for (int i = 1; i < keys.size(); i++) assertTrue(keys.get(i).tryAcquire(id, SECOND + i));
        assertEquals(HOUR, keys.getFirst().remainingNanos(id));
        for (int i = 1; i < keys.size(); i++) assertEquals(SECOND + i, keys.get(i).remainingNanos(id));
    }

    @Test void sameKeyLongAndShortWritersHaveOneWinner() {
        var timer = store.timer("test:shared");
        assertTrue(timer.tryAcquire(id, 1));
        for (int round = 1; round <= 100; round++) {
            clock.addAndGet(round == 1 ? 1 : SECOND);
            long duration = round * HOUR;
            assertEquals(1, race(i -> timer.tryAcquire(id, i % 2 == 0 ? SECOND : duration)));
            assertTrue(timer.remainingNanos(id) > 0);
            timer.reset(id);
        }
    }

    @Test void chargeUpdatesPreserveProgressAndAreIndependentOfOrdinaryTimers() {
        var dash = store.charges("dash", 3, Duration.ofSeconds(4));
        var timer = store.timer("dash");
        assertTrue(timer.tryAcquire(id, HOUR));
        assertEquals(3, dash.available(id));
        assertEquals(new Charges.Result(true, 2, 4 * SECOND), dash.consume(id));
        clock.addAndGet(2 * SECOND);
        assertEquals(new Charges.Result(true, 1, 2 * SECOND), dash.consume(id));
        assertEquals(new Charges.Result(true, 0, 2 * SECOND), dash.consume(id));
        assertEquals(new Charges.Result(false, 0, 2 * SECOND), dash.consume(id));
        clock.addAndGet(2 * SECOND);
        assertEquals(1, dash.available(id));
        dash.reset(id);
        assertEquals(3, dash.available(id));
        assertEquals(HOUR - 4 * SECOND, timer.remainingNanos(id));
        assertEquals(3, race(i -> dash.consume(id).acquired()));
        clock.addAndGet(8 * SECOND);
        assertEquals(2, race(i -> dash.consume(id).acquired()));
    }

    @Test void reloadPreservesCountAndFractionEvenWhenTheNewPeriodNeedsLongerRetention() {
        var dash = store.charges("dash", 3, Duration.ofSeconds(4));
        assertTrue(dash.consume(id).acquired());
        assertThrows(IllegalArgumentException.class, () -> store.charges("dash", 5, Duration.ofSeconds(4)));
        clock.addAndGet(SECOND);
        dash.reconfigure(5, Duration.ofHours(4));
        assertSame(dash, store.charges("dash", 5, Duration.ofHours(4)));
        assertEquals(2, dash.available(id));
        clock.addAndGet(2 * HOUR);
        assertEquals(new Charges.Result(true, 1, HOUR), dash.consume(id));
        clock.addAndGet(HOUR);
        assertEquals(2, dash.available(id));
        dash.reconfigure(1, Duration.ofSeconds(3));
        assertEquals(1, dash.available(id));
        assertEquals(new Charges.Result(true, 0, 3 * SECOND), dash.consume(id));
        assertThrows(IllegalArgumentException.class, () -> dash.reconfigure(0, Duration.ofSeconds(4)));
        assertEquals(0, dash.available(id));
    }

    @Test void migratingASparseChargeKeyLeavesRecoveredAndUnrelatedOwnersFull() {
        var other = store.timer("kits:one");
        IntStream.range(1, 33).forEach(n -> store.timer("kits:key_" + n));
        var dash = store.charges("kits:dash", 2, Duration.ofNanos(3));
        var recovered = UUID.randomUUID();
        var unrelated = UUID.randomUUID();
        assertTrue(other.tryAcquire(unrelated, HOUR));
        assertTrue(dash.consume(recovered).acquired());
        clock.addAndGet(3);
        assertTrue(dash.consume(id).acquired());
        clock.incrementAndGet();
        dash.reconfigure(4, Duration.ofNanos(5));
        assertEquals(4, dash.available(recovered));
        assertEquals(4, dash.available(unrelated));
        assertEquals(HOUR - 4, other.remainingNanos(unrelated));
        assertEquals(new Charges.Result(true, 0, 4), dash.consume(id));
        clock.addAndGet(3);
        assertEquals(0, dash.available(id));
        clock.incrementAndGet();
        assertEquals(1, dash.available(id));
    }

    @Test void fullAtMatchesAnIndependentIncrementalRefillModel() {
        var random = new Random(501281);
        for (int capacity : new int[]{1, 2, 5, 16}) {
            long period = 1000001;
            var key = store.charges("test:charge" + capacity, capacity, Duration.ofNanos(period));
            int count = capacity;
            long anchor = clock.get();
            for (int i = 0; i < 10000; i++) {
                long now = clock.addAndGet(random.nextLong(2 * period));
                long gained = (now - anchor) / period;
                count = (int) Math.min(capacity, count + gained);
                anchor = count == capacity ? now : anchor + gained * period;
                assertEquals(count, key.available(id));
                boolean granted = count > 0;
                if (granted) count--;
                assertEquals(new Charges.Result(granted, count, anchor + period - now), key.consume(id));
            }
        }
    }

    @Test void newSessionHasFreshDebounceWhileCrossSessionTimersStillApply() {
        try (var sessions = SessionRegistry.forStandalone()) {
            var debounce = sessions.keys().register("test:debounce", _ -> new SessionCooldown(), null, false);
            var portal = store.timer("sky:portal");
            var active = sessions.attachSynthetic(id, null);
            assertTrue(active.getOrCreate(debounce).tryAcquire(HOUR));
            assertFalse(active.getOrCreate(debounce).tryAcquire(HOUR));
            assertTrue(portal.tryAcquire(id, HOUR));
            sessions.detachPlayer(id);
            assertNull(active.get(debounce));
            assertTrue(sessions.attachSynthetic(id, null).getOrCreate(debounce).tryAcquire(HOUR));
            assertFalse(portal.tryAcquire(id, HOUR));
        }
    }

    private static long race(IntPredicate attempt) {
        var start = new CompletableFuture<Void>();
        var calls = IntStream.range(0, 16).mapToObj(i -> start.thenApplyAsync(_ -> attempt.test(i))).toList();
        start.complete(null);
        return calls.stream().filter(CompletableFuture::join).count();
    }
}
