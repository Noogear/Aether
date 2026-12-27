package com.aether.gameplay.common;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.economy.MoneyMath128;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GameplayCommonTest {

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
