package com.aether.engine.ui.hud;

import com.aether.core.loop.ShardedEventLoop;
import com.aether.core.loop.ShardedEventLoopGroup;
import com.aether.engine.internal.HudOutput;
import com.aether.engine.internal.SessionInternalAccess;
import com.aether.engine.session.AetherSession;
import com.aether.engine.ui.hud.HudArbitrator.ActionBarSpec;
import com.aether.engine.ui.hud.HudArbitrator.BossBarSpec;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

final class HudArbitratorTest {
    private final UUID id = UUID.randomUUID();
    private final Key base = Key.key("test", "base");
    private final Key top = Key.key("test", "top");
    private final Component a = Component.text("A");
    private final Component b = Component.text("B");
    private final List<Component> messages = new ArrayList<>();
    private final List<Component> visible = new ArrayList<>();
    private final List<String> changes = new ArrayList<>();
    private long now;
    private Runnable onSend;
    private int bindings;
    private boolean connected = true;
    private boolean rejectRemove;
    private final HudFixture f = new HudFixture(2, () -> now, player -> {
        bindings++;
        return connected ? new Sink() : null;
    });
    private final HudArbitrator hud = f.hud;

    private AetherSession login = f.attach(id);

    @AfterEach void close() { f.close(); }

    private final class Sink implements HudOutput {
        private final ShardedEventLoop owner;

        Sink() { this(f.loops.shardFor(id)); }
        Sink(ShardedEventLoop owner) { this.owner = owner; }

        @Override public void actionBar(Component message) {
            if (owner.isRunning()) assertSame(owner, ShardedEventLoop.current());
            messages.add(message);
            Runnable callback = onSend;
            onSend = null;
            if (callback != null) callback.run();
        }

        @Override public Bar show(BossBar model) {
            var title = model.name();
            assertTrue(visible.size() < 2);
            visible.add(title);
            changes.add("add");
            return new Bar() {
                private Component displayed = title;
                @Override public void title(Component text) {
                    visible.set(visible.indexOf(displayed), text);
                    displayed = text;
                    changes.add("name");
                }
                @Override public void progress(float value) { changes.add("progress"); }
                @Override public void style(BossBar.Color c, BossBar.Overlay o) { changes.add("style"); }
                @Override public void remove() {
                    if (rejectRemove) throw new RejectedExecutionException(displayed.toString());
                    assertTrue(visible.remove(displayed));
                    changes.add("remove");
                }
            };
        }
    }

    private void advance(long millis) {
        now += millis * 1_000_000;
        f.tick();
    }

    private void assertIdle() {
        assertArrayEquals(new int[]{0}, f.loops.tickCounts());
        assertNull(f.sessions.require(id).get(hud.hudKey));
    }

    private static BossBarSpec spec(int priority, Component text, long ttl) {
        return new BossBarSpec(priority, text, 0.5f, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS, ttl);
    }

    @Test void staggeredHeartbeatRefreshesWinnerThenRestoresCoveredSource() {
        hud.setActionBar(login, base, 10, a, 0);
        hud.setActionBar(login, top, 50, b, 2_000);
        assertTrue(messages.isEmpty());
        f.drain();
        assertEquals(List.of(a, b), messages);
        assertArrayEquals(new int[]{1}, f.loops.tickCounts());
        advance(500);
        assertEquals(2, messages.size());
        advance(600);
        advance(1000);
        assertEquals(List.of(a, b, b, a), messages);
        hud.clearActionBar(login, base);
        f.drain();
        assertEquals(Component.empty(), messages.getLast());
        assertIdle();
    }

    @Test void coveredExpiryAndEqualRankReplacementPreserveTheRightWinner() {
        now = -100_000_000L;
        var c = Component.text("C");
        hud.setActionBar(login, base, 1, a, 0);
        hud.setActionBar(login, top, 1, b, 0);
        hud.setActionBar(login, base, 1, a, 250);
        hud.setActionBar(login, Key.key("test", "cover"), 2, c, 500);
        f.drain();
        advance(250);
        assertEquals(4, messages.size());
        advance(250);
        assertEquals(List.of(a, b, a, c, b), messages);
    }

    @Test void bossLayersReleaseSlotsBeforeRevealAndPermanentBarsNeedNoClock() {
        hud.setBossBar(login, base, spec(1, a, 0));
        hud.setBossBar(login, top, spec(2, b, 0));
        hud.setBossBar(login, top, spec(2, b, 0));
        f.drain();
        assertArrayEquals(new int[]{0}, f.loops.tickCounts());
        assertEquals(List.of("add", "add"), changes);
        for (int i = 3; i <= 4; i++) {
            hud.setBossBar(login, Key.key("test", "bar_" + i), spec(i, Component.text(i), 500));
        }
        f.drain();
        assertEquals(List.of(Component.text(3), Component.text(4)), visible);
        assertArrayEquals(new int[]{1}, f.loops.tickCounts());
        advance(500);
        assertEquals(List.of(b, a), visible);
        assertArrayEquals(new int[]{0}, f.loops.tickCounts());
        hud.clearBossBar(login, base);
        hud.setBossBar(login, top, spec(5, b, 10));
        f.drain();
        advance(10);
        assertTrue(visible.isEmpty());
        assertIdle();
    }

    @Test void visibleBossEmitsOnlyChangedFieldsAndClearRevealsNext() {
        hud.setBossBar(login, base, spec(5, a, 0));
        hud.setBossBar(login, base, spec(3, b, 0));
        var changed = new BossBarSpec(3, b, 1, BossBar.Color.RED, BossBar.Overlay.NOTCHED_10, 0);
        hud.setBossBar(login, base, changed);
        hud.setBossBar(login, base, changed);
        f.drain();
        assertEquals(List.of("add", "name", "progress", "style"), changes);
        hud.setBossBar(login, top, spec(5, a, 0));
        hud.setBossBar(login, Key.key("test", "event"), spec(2, Component.text("hidden"), 0));
        hud.clearBossBar(login, top);
        f.drain();
        assertEquals(List.of(b, Component.text("hidden")), visible);
    }

    @Test void countdownSkipsMissedFramesRestoresSourceAndScopesCancellation() {
        var frames = List.of(Component.text("1"), Component.text("2"), Component.text("3"));
        hud.setActionBar(login, base, 1, a, 0);
        var old = hud.openActionBar(login, top, 2);
        assertTrue(old.countdown(frames, 3_000_000_000L));
        hud.openActionBar(login, top, 2).countdown(frames, 3_000_000_000L);
        old.close();
        f.drain();
        advance(400);
        advance(1600);
        advance(1000);
        hud.openActionBar(login, top, 2).countdown(frames, now - 1);
        f.drain();
        assertEquals(List.of(a, frames.getLast(), frames.getFirst(), a), messages);
    }

    @Test void queuedTtlIsMeasuredFromSubmissionAndExpiredFirstPublishDoesNotSubscribe() {
        hud.openActionBar(login, base, 1).countdown(List.of(a), now - 1);
        hud.setActionBar(login, base, 1, a, 100);
        hud.setBossBar(login, top, spec(2, b, 100));
        advance(101);
        assertTrue(messages.isEmpty());
        assertTrue(visible.isEmpty());
        assertIdle();
    }

    @Test void sameShardAndReentrantWritesCannotOvertakeAcceptedCommands() {
        var loop = f.loops.shardFor(id);
        loop.execute(() -> hud.setActionBar(login, base, 1, b, 0));
        hud.setActionBar(login, base, 1, a, 0);
        onSend = () -> hud.clearActionBar(login, base);
        assertEquals(1, f.scheduler.pending());
        f.drain();
        assertEquals(List.of(a, b, Component.empty()), messages);
        assertIdle();
    }

    @Test void scopedDisplayIgnoresLateUpdatesAndNeverClearsItsSuccessor() {
        var first = hud.openActionBar(login, base, 10);
        var next = hud.openActionBar(login, base, 10);
        first.show(a, 100);
        next.show(b, 100);
        first.close();
        first.show(a, 100);
        next.close();
        next.close();
        f.drain();
        assertEquals(List.of(a, b, Component.empty()), messages);
        assertIdle();
    }

    @Test void channelInactiveWithoutQuitDisposesStaticAndTimedLayers() {
        hud.setBossBar(login, base, spec(1, a, 0));
        hud.setActionBar(login, base, 1, a, 0);
        f.drain();
        var session = f.sessions.require(id);
        f.sessions.requireCapability(SessionInternalAccess.class).endPlaySession(id, null);
        f.drain();
        assertNull(f.sessions.find(id));
        assertNull(session.get(hud.hudKey));
        assertArrayEquals(new int[]{0}, f.loops.tickCounts());
        assertEquals(List.of(a), messages);
        assertEquals(List.of("add"), changes);
    }

    @Test void queuedUpdatesOldHandlesAndDetachCannotTargetNewLogin() {
        var op = hud.openActionBar(login, base, 10);
        var countdown = hud.openActionBar(login, base, 1);
        assertTrue(countdown.countdown(List.of(a), 1_000_000L));
        f.drain();
        hud.clearActionBar(login, base);
        hud.setActionBar(login, base, 10, Component.text("stale"), 0);
        f.sessions.detachPlayer(id);
        login = f.attach(id);
        hud.setActionBar(login, base, 1, b, 0);
        op.show(a, 0);
        op.close();
        countdown.close();
        f.drain();
        assertEquals(List.of(a, b), messages);
        assertArrayEquals(new int[]{1}, f.loops.tickCounts());
        hud.clearActionBar(login, base);
        f.drain();
        assertIdle();
    }

    @Test void lateTeleportCallbacksUseTheCapturedLoginEvenWhenFirstInvokedAfterReconnect() {
        var original = login;
        f.sessions.detachPlayer(id);
        login = f.attach(id);
        hud.setActionBar(login, base, 1, b, 0);
        f.drain();
        hud.clearActionBar(original, base);
        hud.openActionBar(original, base, 80).countdown(List.of(a), 2_000_000_000L);
        hud.setBossBar(original, top, spec(1, a, 0));
        f.drain();
        assertEquals(List.of(b), messages);
        assertTrue(visible.isEmpty());
        assertNull(original.get(hud.hudKey));
        assertArrayEquals(new int[]{1}, f.loops.tickCounts());
    }

    @Test void connectionUnavailableCannotLeaveAnActiveSlotAndHeartbeatReusesBinding() {
        connected = false;
        hud.setActionBar(login, base, 1, a, 0);
        f.drain();
        assertIdle();
        connected = true;
        hud.setActionBar(login, base, 1, b, 0);
        f.drain();
        advance(1000);
        advance(1000);
        assertEquals(2, bindings);
        assertEquals(List.of(b, b, b), messages);
    }

    @Test void concurrentPublishersShareOneDispatchAndKeepHighestPriority() {
        var keys = IntStream.range(0, 24).mapToObj(i -> Key.key("test", "source_" + i)).toList();
        IntStream.range(0, keys.size()).parallel().forEach(i ->
                hud.setActionBar(login, keys.get(i), i, Component.text(i), 0));
        assertEquals(1, f.scheduler.pending());
        f.drain();
        assertEquals(Component.text(23), messages.getLast());
        keys.parallelStream().forEach(key -> hud.clearActionBar(login, key));
        assertEquals(1, f.scheduler.pending());
        f.drain();
        assertEquals(Component.empty(), messages.getLast());
        assertIdle();
    }

    @Test void manyOwnersShareFourClocksAndRefreshInTenEvenPhases() {
        var owners = IntStream.range(0, 400).mapToObj(i -> new UUID(0, i)).toList();
        var routing = new java.util.concurrent.atomic.AtomicReference<ShardedEventLoopGroup>();
        try (var batch = new HudFixture(4, 1, () -> now, player ->
                new Sink(routing.get().shardFor(player.playerId())))) {
            routing.set(batch.loops);
            owners.forEach(batch::attach);
            owners.parallelStream().forEach(player -> batch.hud.setActionBar(batch.sessions.require(player), top, 5, a, 0));
            assertEquals(4, batch.scheduler.pending());
            batch.drain();
            assertEquals(4, batch.scheduler.activeClocks());
            assertArrayEquals(new int[]{100, 100, 100, 100}, batch.loops.tickCounts());
            assertEquals(400, messages.size());
            now = 1_000_000_000L;
            for (int phase = 1; phase <= 10; phase++) {
                batch.scheduler.pulse();
                assertEquals(400 + 40 * phase, messages.size());
            }
            owners.forEach(batch.sessions::detachPlayer);
            batch.drain();
            assertEquals(0, batch.scheduler.activeClocks());
        }
    }

    @Test void replacementChangesRankWithoutUpdatingHiddenBars() {
        var third = Key.key("test", "third");
        hud.setBossBar(login, base, spec(1, a, 0));
        hud.setBossBar(login, top, spec(1, b, 0));
        hud.setBossBar(login, third, spec(1, Component.text("third"), 0));
        hud.setBossBar(login, top, spec(0, Component.text("changed"), 0));
        f.drain();
        assertEquals(List.of(Component.text("third"), a), visible);
        assertFalse(changes.contains("name"));
        hud.clearBossBar(login, base);
        f.drain();
        assertEquals(List.of(Component.text("third"), Component.text("changed")), visible);
    }

    @Test void failedOutputRetiresOnlyItsStateAndReportsTheFailure() {
        hud.setBossBar(login, top, spec(2, b, 0));
        onSend = () -> { throw new IllegalStateException("send failed"); };
        hud.setActionBar(login, base, 1, a, 0);
        f.drain();
        assertEquals("send failed", f.failures.removeFirst().getMessage());
        assertTrue(visible.isEmpty());
        assertIdle();
        hud.setActionBar(login, base, 1, b, 0);
        f.drain();
        assertEquals(b, messages.getLast());
    }

    @Test void failedRemoveDuringTeardownDoesNotSkipOtherVisibleIds() {
        hud.setBossBar(login, base, spec(1, a, 0));
        hud.setBossBar(login, top, spec(2, b, 0));
        f.drain();
        rejectRemove = true;
        hud.close();
        f.drain();
        var failure = f.failures.removeFirst();
        assertInstanceOf(RejectedExecutionException.class, failure);
        assertEquals(b.toString(), failure.getMessage());
        assertEquals(1, failure.getSuppressed().length);
        assertEquals(a.toString(), failure.getSuppressed()[0].getMessage());
        assertIdle();
    }

    @Test void failedPublishIsObservableAndNeverAcquiresASlot() {
        f.scheduler.reject = true;
        assertFalse(hud.setActionBar(login, base, 1, a, 0));
        assertFalse(hud.setBossBar(login, base, spec(1, a, 0)));
        var display = hud.openActionBar(login, base, 1);
        assertFalse(display.show(a, 0));
        assertFalse(display.countdown(List.of(a), 1_000_000L));
        assertEquals(4, f.failures.size());
        f.failures.forEach(error -> assertInstanceOf(RejectedExecutionException.class, error));
        f.failures.clear();
        assertIdle();
    }

    @Test void operationCanContinueAfterARefusedFrame() {
        var display = hud.openActionBar(login, base, 1);
        f.scheduler.reject = true;
        assertFalse(display.show(a, 0));
        f.scheduler.reject = false;
        assertTrue(display.show(b, 0));
        display.close();
        f.drain();
        assertEquals(List.of(b, Component.empty()), messages);
        assertInstanceOf(RejectedExecutionException.class, f.failures.removeFirst());
        assertIdle();
    }

    @Test void rejectedCloseReleasesThePersistentDisplayBeforeItsNextHeartbeat() {
        var op = hud.openActionBar(login, base, 10);
        op.show(a, 0);
        f.drain();
        f.scheduler.reject = true;
        op.close();
        f.scheduler.reject = false;
        assertInstanceOf(RejectedExecutionException.class, f.failures.removeFirst());
        advance(1200);
        assertEquals(List.of(a, Component.empty()), messages);
        assertIdle();
        op.show(b, 0);
        f.drain();
        assertIdle();
    }

    @Test void rejectedDisconnectStillReleasesLastClockAndOriginalSession() {
        hud.setActionBar(login, base, 1, a, 0);
        f.drain();
        f.scheduler.reject = true;
        f.sessions.detachPlayer(id);
        f.scheduler.reject = false;
        assertInstanceOf(RejectedExecutionException.class, f.failures.removeFirst());
        assertNull(login.get(hud.hudKey));
        assertEquals(0, f.scheduler.activeClocks());
        assertArrayEquals(new int[]{0}, f.loops.tickCounts());
        assertEquals(List.of(a), messages);
    }

    @Test void pendingCommandsCannotRecreateClosedHud() {
        hud.setActionBar(login, base, 1, a, 0);
        f.drain();
        hud.setActionBar(login, base, 1, b, 0);
        hud.close();
        f.drain();
        assertEquals(List.of(a, Component.empty()), messages);
        assertIdle();
    }

    @Test void hostStopsShardsBeforeReleasingHudAndUnregistersBothChannels() {
        hud.setActionBar(login, base, 1, a, 0);
        hud.setBossBar(login, top, spec(2, b, 0));
        f.drain();
        f.loops.close();
        hud.close();
        assertTrue(visible.isEmpty());
        assertEquals(List.of(a, Component.empty()), messages);
        assertIdle();
    }

    @Test void batchedActionBarsEmitSingleWinningPacketAndPreserveCoveredLayers() {
        Key mid = Key.key("test", "mid");
        Component c = Component.text("C");
        assertTrue(hud.setActionBars(login, List.of(
                new ActionBarSpec(base, 1, a, 3000),
                new ActionBarSpec(top, 10, b, 1000),
                new ActionBarSpec(mid, 5, c, 2000)
        )));
        f.drain();
        assertEquals(List.of(b), messages);
        advance(1000);
        assertEquals(List.of(b, c), messages);
        advance(1000);
        assertEquals(List.of(b, c, a), messages);
        advance(1000);
        assertEquals(List.of(b, c, a, Component.empty()), messages);
        assertIdle();
    }
}
