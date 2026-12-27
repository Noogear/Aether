package com.aether.gameplay.teleport;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SafeTeleportServiceTest {
    @Test
    void unsafeFloorClassifierRejectsPermeableHazardsAndAcceptsSolidShapes() {
        assertTrue(SafeFloorProbe.isUnsafeFloorName("OAK_FENCE"));
        assertTrue(SafeFloorProbe.isUnsafeFloorName("COBBLESTONE_WALL"));
        assertTrue(SafeFloorProbe.isUnsafeFloorName("GLASS_PANE"));
        assertTrue(SafeFloorProbe.isUnsafeFloorName("WHITE_CARPET"));
        assertTrue(SafeFloorProbe.isUnsafeFloorName("IRON_BARS"));
        assertTrue(SafeFloorProbe.isUnsafeFloorName("SCAFFOLDING"));
        assertFalse(SafeFloorProbe.isUnsafeFloorName("STONE_SLAB"));
        assertFalse(SafeFloorProbe.isUnsafeFloorName("OAK_STAIRS"));
        assertFalse(SafeFloorProbe.isUnsafeFloorName("GLASS"));
        assertFalse(SafeFloorProbe.isUnsafeFloorName("STONE"));
    }

    @Test
    void optionsValidateBoundsAndExposeImmediatePreset() {
        assertEquals(0, SafeTeleportService.Options.IMMEDIATE.warmupTicks());
        assertThrows(IllegalArgumentException.class, () -> new SafeTeleportService.Options(-1, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new SafeTeleportService.Options(0, -1, false));
        assertEquals(5, SafeTeleportService.Result.Reason.values().length);
        var failed = new SafeTeleportService.Result.Failed(SafeTeleportService.Result.Reason.NO_SAFE_SPOT, "void");
        assertFalse(failed.succeeded());
    }

    @Test
    void protectFallResetsPlayerFallDistance() {
        AtomicReference<Float> fall = new AtomicReference<>(18.5F);
        UUID id = UUID.randomUUID();
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setFallDistance" -> {
                        fall.set((Float) args[0]);
                        yield null;
                    }
                    case "getUniqueId" -> id;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var state = new SafeTeleportService.TeleportState();
        state.protectFall(player);
        assertEquals(0.0F, fall.get());
        assertTrue(state.landingUntilNanos.get() != null);
    }

    @Test
    void warmupUsesOneFiveTickClockAndFinishesExactlyAtTheRequestedTick() {
        var origin = new Location(null, 0, 0, 0);
        for (int ticks = 1; ticks <= 201; ticks++) {
            var wait = new SafeTeleportService.Warmup(origin, ticks);
            int first = SafeTeleportService.Warmup.firstDelay(ticks);
            assertTrue(first >= 1 && first <= 5);
            assertEquals(0, wait.left % 5);
            assertEquals(ticks, first + wait.left);
        }
    }

    @Test
    void warmupFramesRoundHalfUpAndReuseConfiguredDurations() {
        for (int tick = 1; tick <= 1201; tick++) {
            String text = String.format(java.util.Locale.ROOT, "%.1fs", Math.max(0.1, tick / 20.0));
            assertEquals(text, ((net.kyori.adventure.text.TextComponent) SafeTeleportService.Warmup.frame(tick)).content());
        }
        assertSame(SafeTeleportService.Warmup.frame(1199), SafeTeleportService.Warmup.frame(1200));
    }

    @Test
    void failedTeleportRevokesOnlyItsOwnFallProtection() {
        var state = new SafeTeleportService.TeleportState();
        var next = new AtomicReference<CompletableFuture<Boolean>>();
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setFallDistance" -> null;
                    case "teleportAsync" -> {
                        if (next.get() == null) throw new IllegalStateException("dispatch rejected");
                        yield next.get();
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        var to = new Location(null, 1, 2, 3);
        assertThrows(IllegalStateException.class, () -> state.teleport(player, to));
        assertNull(state.landingUntilNanos.get());
        next.set(CompletableFuture.completedFuture(false));
        assertFalse(state.teleport(player, to).resultNow());
        assertNull(state.landingUntilNanos.get());
        next.set(CompletableFuture.failedFuture(new IllegalArgumentException()));
        assertTrue(state.teleport(player, to).isCompletedExceptionally());
        assertNull(state.landingUntilNanos.get());

        var stale = new CompletableFuture<Boolean>();
        next.set(stale);
        var first = state.teleport(player, to);
        next.set(CompletableFuture.completedFuture(true));
        assertTrue(state.teleport(player, to).resultNow());
        Long latest = state.landingUntilNanos.get();
        stale.complete(false);
        assertFalse(first.resultNow());
        assertSame(latest, state.landingUntilNanos.get());
    }
}
