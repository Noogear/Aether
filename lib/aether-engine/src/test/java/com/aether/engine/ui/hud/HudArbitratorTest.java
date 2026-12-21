package com.aether.engine.ui.hud;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class HudArbitratorTest {

    @Test
    void actionBarPreemptsByPriorityResumesAfterExpiryAndRefreshesBeforeFade() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        RecordingSink sink = new RecordingSink();
        UUID playerId = UUID.randomUUID();
        Key manaKey = Key.key("aether", "mana");
        Key sellKey = Key.key("aether", "auto_sell");

        try (HudArbitrator hud = new HudArbitrator(2, clock::get, sink)) {
            Component mana = Component.text("Mana 100/100");
            Component sell = Component.text("Sold 64x for $120");

            hud.setActionBar(playerId, manaKey, 10, mana, 0L);
            assertEquals(List.of(mana), sink.actionBars);

            hud.setActionBar(playerId, sellKey, 50, sell, 2_000L);
            assertEquals(List.of(mana, sell), sink.actionBars);

            clock.addAndGet(1_100_000_000L);
            hud.tick();
            assertEquals(3, sink.actionBars.size());
            assertEquals(sell, sink.actionBars.getLast());

            clock.addAndGet(1_000_000_000L);
            hud.tick();
            assertEquals(4, sink.actionBars.size());
            assertEquals(mana, sink.actionBars.getLast());

            hud.clearActionBar(playerId, manaKey);
            assertEquals(Component.empty(), sink.actionBars.getLast());
            assertEquals(0, hud.trackedPlayerCount());
        }
    }

    @Test
    void bossBarRespectsSlotCapCoalescesIdenticalUpdatesAndCleansUpOnQuit() {
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        RecordingSink sink = new RecordingSink();
        UUID playerId = UUID.randomUUID();

        Key quest = Key.key("aether", "quest");
        Key boss = Key.key("aether", "boss");
        Key event = Key.key("aether", "event");

        try (HudArbitrator hud = new HudArbitrator(2, clock::get, sink)) {
            var questSpec = new HudArbitrator.BossBarSpec(10, Component.text("Quest"), 0.5F, BossBar.Color.BLUE, BossBar.Overlay.PROGRESS, 0L);
            var bossSpec = new HudArbitrator.BossBarSpec(30, Component.text("Boss"), 0.9F, BossBar.Color.RED, BossBar.Overlay.NOTCHED_10, 0L);
            var eventSpec = new HudArbitrator.BossBarSpec(20, Component.text("Event"), 0.2F, BossBar.Color.GREEN, BossBar.Overlay.PROGRESS, 0L);

            hud.setBossBar(playerId, quest, questSpec);
            hud.setBossBar(playerId, boss, bossSpec);
            assertEquals(2, sink.visibleBars.size());
            assertEquals(2, sink.showCalls);

            hud.setBossBar(playerId, boss, bossSpec);
            assertEquals(2, sink.showCalls);
            assertEquals(0, sink.hideCalls);

            hud.setBossBar(playerId, event, eventSpec);
            assertEquals(2, sink.visibleBars.size());
            assertEquals(1, sink.hideCalls);
            assertEquals(3, sink.showCalls);

            hud.clearBossBar(playerId, boss);
            assertEquals(2, sink.visibleBars.size());
            assertEquals(2, sink.hideCalls);
            assertEquals(4, sink.showCalls);

            hud.onPlayerQuit(playerId);
            assertTrue(sink.visibleBars.isEmpty());
            assertEquals(0, hud.trackedPlayerCount());

            // Offline player auto-pruned during tick even without explicit PlayerQuitEvent
            hud.setActionBar(playerId, quest, 10, Component.text("Offline"), 0L);
            assertEquals(1, hud.trackedPlayerCount());
            sink.online = false;
            hud.tick();
            assertEquals(0, hud.trackedPlayerCount());
        }
    }

    private static final class RecordingSink implements HudPlayerState.HudSink {
        final List<Component> actionBars = new ArrayList<>();
        final Set<BossBar> visibleBars = new LinkedHashSet<>();
        boolean online = true;
        int showCalls;
        int hideCalls;

        @Override public boolean isPlayerOnline(UUID playerId) { return online; }
        @Override public void sendActionBar(UUID playerId, Component message) { actionBars.add(message); }
        @Override public void showBossBar(UUID playerId, BossBar bar) { visibleBars.add(bar); showCalls++; }
        @Override public void hideBossBar(UUID playerId, BossBar bar) { visibleBars.remove(bar); hideCalls++; }
    }
}
