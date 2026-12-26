package com.aether.gameplay.common;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.economy.MoneyMath128;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GameplayCommonTest {

    @Test
    void cooldownStoreHandlesSimpleCooldownsAndMonotonicExpiry() {
        AtomicLong clock = new AtomicLong(10_000_000_000L);
        CooldownStore store = new CooldownStore(64, clock::get);
        UUID player = UUID.randomUUID();

        assertEquals(0L, store.remainingNanos(player, "heal"));
        assertEquals(0L, store.remainingMillis(player, "heal"));

        assertTrue(store.tryAcquire(player, "heal", Duration.ofMillis(2500)));
        assertFalse(store.tryAcquire(player, "heal", Duration.ofMillis(2500)));
        assertTrue(store.remainingNanos(player, "heal") > 0L);
        assertEquals(2500L, store.remainingMillis(player, "heal"));

        clock.addAndGet(1_200_000_000L);
        assertEquals(1300L, store.remainingMillis(player, "heal"));

        clock.addAndGet(1_300_000_000L);
        assertEquals(0L, store.remainingNanos(player, "heal"));
        assertTrue(store.tryAcquire(player, "heal", Duration.ofSeconds(1)));

        store.reset(player, "heal");
        assertEquals(0L, store.remainingNanos(player, "heal"));

        // Long 6-hour cooldown must stay alive without premature eviction or nanosecond overflow
        assertTrue(store.tryAcquire(player, "daily_kit", Duration.ofHours(6)));
        clock.addAndGet(Duration.ofHours(2).toNanos());
        assertTrue(store.remainingNanos(player, "daily_kit") > 0L);
        assertEquals(Duration.ofHours(4).toMillis(), store.remainingMillis(player, "daily_kit"));
        clock.addAndGet(Duration.ofHours(4).toNanos() - 1);
        assertEquals(1L, store.remainingNanos(player, "daily_kit"));
        clock.incrementAndGet();
        assertEquals(0L, store.remainingNanos(player, "daily_kit"));
        assertTrue(store.tryAcquire(player, "daily_kit", Duration.ofHours(1)));
    }

    @Test
    void cooldownStorePreservesFractionalChargeProgressAcrossConsumptions() {
        AtomicLong clock = new AtomicLong(5_000_000_000L);
        CooldownStore store = new CooldownStore(64, clock::get);
        UUID player = UUID.randomUUID();
        Duration period = Duration.ofSeconds(4);

        assertEquals(3, store.availableCharges(player, "dash", 3, period));

        // Consume first charge -> 2 left, recharge clock starts at t=0
        CooldownStore.ChargeResult r1 = store.tryConsumeCharge(player, "dash", 3, period);
        assertTrue(r1.acquired());
        assertEquals(2, r1.remainingCharges());
        assertEquals(4000L, r1.nextRechargeMillis());

        // Advance 2 seconds (halfway to recharge) and consume 2nd charge -> fractional progress preserved
        clock.addAndGet(2_000_000_000L);
        CooldownStore.ChargeResult r2 = store.tryConsumeCharge(player, "dash", 3, period);
        assertTrue(r2.acquired());
        assertEquals(1, r2.remainingCharges());
        assertEquals(2000L, r2.nextRechargeMillis());

        // Consume 3rd -> empty, still only 2s left until next charge
        CooldownStore.ChargeResult r3 = store.tryConsumeCharge(player, "dash", 3, period);
        assertTrue(r3.acquired());
        assertEquals(0, r3.remainingCharges());
        assertEquals(2000L, r3.nextRechargeMillis());

        // 4th fails while empty
        CooldownStore.ChargeResult r4 = store.tryConsumeCharge(player, "dash", 3, period);
        assertFalse(r4.acquired());
        assertEquals(0, r4.remainingCharges());

        // Advance remaining 2 seconds -> regains 1 charge
        clock.addAndGet(2_000_000_000L);
        assertEquals(1, store.availableCharges(player, "dash", 3, period));
    }

    @Test
    void moneyMathSaturatingAddAndUtcEpochDayStayExact() {
        assertEquals(Long.MAX_VALUE, MoneyMath128.saturatingAdd(Long.MAX_VALUE - 5, 10));
        assertEquals(Long.MIN_VALUE, MoneyMath128.saturatingAdd(Long.MIN_VALUE + 5, -10));
        assertEquals(42L, MoneyMath128.saturatingAdd(12L, 30L));
        assertEquals(0L, MoneyMath128.utcEpochDay(0L));
        assertEquals(1L, MoneyMath128.utcEpochDay(86_400_000L));
        assertEquals(-1L, MoneyMath128.utcEpochDay(-1L));
    }

    @Test
    void batchedPlayerNotifierMergesNumericEventsAndFlushesOnce() {
        List<String> delivered = new ArrayList<>();
        UUID p1 = UUID.randomUUID();
        UUID p2 = UUID.randomUUID();

        try (BatchedPlayerNotifier<BatchedPlayerNotifier.NumericSummary> notifier = BatchedPlayerNotifier.numeric(
                s -> Component.text("items=" + s.count() + ",coins=" + s.amount() + ",batches=" + s.batches()),
                (id, msg) -> delivered.add(id + ":" + PlainTextComponentSerializer.plainText().serialize(msg))
        )) {
            notifier.record(p1, BatchedPlayerNotifier.NumericSummary.of(32, 100));
            notifier.record(p1, BatchedPlayerNotifier.NumericSummary.of(64, 250));
            notifier.record(p2, BatchedPlayerNotifier.NumericSummary.of(10, 50));
            assertEquals(2, notifier.pendingPlayerCount());

            assertEquals(2, notifier.flushAll());
            assertEquals(0, notifier.pendingPlayerCount());
            assertTrue(delivered.contains(p1 + ":items=96,coins=350,batches=2"));
            assertTrue(delivered.contains(p2 + ":items=10,coins=50,batches=1"));

            // Quit cleanup drops pending when deliverPending=false
            notifier.record(p1, BatchedPlayerNotifier.NumericSummary.of(5, 10));
            notifier.onPlayerQuit(p1, false);
            assertEquals(0, notifier.pendingPlayerCount());
        }
    }

    @Test
    void notifierSleepsWhenIdleAndCancelsOutstandingBatchOnClose() {
        var timers = new ArrayList<Runnable>();
        var delivered = new ArrayList<Component>();
        UUID id = UUID.randomUUID();
        try (var notifier = new BatchedPlayerNotifier<Integer>(Integer::sum, Component::text,
                (player, text) -> delivered.add(text))) {
            notifier.start((delay, task) -> {
                assertEquals(1500L, delay);
                timers.add(task);
                return () -> timers.remove(task);
            }, 1500);
            assertTrue(timers.isEmpty());
            notifier.record(id, 1);
            notifier.record(id, 2);
            assertEquals(1, timers.size());
            timers.removeFirst().run();
            assertEquals(List.of(Component.text(3)), delivered);
            assertTrue(timers.isEmpty());
            notifier.record(id, 4);
            assertEquals(1, timers.size());
        }
        assertTrue(timers.isEmpty());
        assertEquals(1, delivered.size());
    }

    @Test
    void pendingNoticesDrainOnceOnQuitAndShutdownEvenWithALateTimer() {
        var sessions = SessionRegistry.forStandalone();
        var delivered = new ArrayList<Component>();
        var timers = new ArrayList<Runnable>();
        try (var scope = new ResourceScope(e -> { throw new AssertionError(e); })) {
            var notifier = scope.own(new BatchedPlayerNotifier<Integer>(Integer::sum, Component::text,
                    (id, message) -> delivered.add(message)));
            notifier.bindSessions(sessions, scope, true);
            notifier.start((delay, task) -> {
                timers.add(task);
                return () -> {};
            }, 1500);
            var id = UUID.randomUUID();
            sessions.attachSynthetic(id, null);
            notifier.record(id, 1);
            notifier.record(id, 2);
            sessions.detachPlayer(id);
            assertEquals(List.of(Component.text(3)), delivered);
            notifier.record(UUID.randomUUID(), 4);
        }
        timers.forEach(Runnable::run);
        assertEquals(List.of(Component.text(3), Component.text(4)), delivered);
    }
}
