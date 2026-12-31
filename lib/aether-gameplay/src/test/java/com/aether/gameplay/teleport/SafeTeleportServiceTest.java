package com.aether.gameplay.teleport;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.EnumSet;
import java.util.List;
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
        var group = EnumSet.of(Material.OAK_FENCE, Material.COBBLESTONE_WALL, Material.GLASS_PANE, Material.WHITE_CARPET,
                Material.IRON_CHAIN, Material.COPPER_CHAIN, Material.WAXED_OXIDIZED_COPPER_CHAIN,
                Material.IRON_BARS, Material.COPPER_BARS, Material.WAXED_OXIDIZED_COPPER_BARS);
        var probe = new SafeFloorProbe(List.of(group));
        for (Material material : group) assertTrue(Double.isNaN(probe.standableTopY(material, 64, 1)), material.name());
        group.clear();
        assertTrue(Double.isNaN(probe.standableTopY(Material.IRON_CHAIN, 64, 1)));
        assertTrue(Double.isNaN(probe.standableTopY(Material.SCAFFOLDING, 64, 1)));
        assertEquals(64.5, probe.standableTopY(Material.STONE_SLAB, 64, 0.5));
        for (var solid : List.of(Material.OAK_STAIRS, Material.GLASS, Material.STONE)) {
            assertEquals(65, probe.standableTopY(solid, 64, 1));
        }
    }

    @Test
    void optionsValidateBoundsAndExposeImmediatePreset() {
        assertEquals(0, SafeTeleportService.Options.IMMEDIATE.warmupTicks());
        assertThrows(IllegalArgumentException.class, () -> new SafeTeleportService.Options(-1, 0, 0, null, false, false, 0));
        assertThrows(IllegalArgumentException.class, () -> new SafeTeleportService.Options(0, 0, -1, null, false, false, 0));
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
            var wait = new TeleportWarmup(origin, new SafeTeleportService.Options(0, 0, ticks, null, true, true, 0));
            int first = TeleportWarmup.firstDelay(ticks);
            assertTrue(first >= 1 && first <= 5);
            assertEquals(0, wait.left % 5);
            assertEquals(ticks, first + wait.left);
        }
    }

    @Test
    void warmupFramesRoundHalfUpAndReuseConfiguredDurations() {
        for (int tick = 1; tick <= 1201; tick++) {
            String text = String.format(java.util.Locale.ROOT, "%.1fs", Math.max(0.1, tick / 20.0));
            assertEquals(text, ((net.kyori.adventure.text.TextComponent) TeleportWarmup.frame(tick)).content());
        }
        assertSame(TeleportWarmup.frame(1199), TeleportWarmup.frame(1200));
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

    @Test void hazardousBlocksCannotBeFloorsOrClearance() {
        var probe = new SafeFloorProbe(List.of());
        for (var block : java.util.List.of(org.bukkit.Material.TNT, org.bukkit.Material.SCULK_SHRIEKER)) {
            assertTrue(Double.isNaN(probe.standableTopY(block, 64, 1)));
            assertFalse(probe.isClear(block, true));
        }
    }

    @Test void verticalSearchIsBoundedEvenOnHalfBlocks() {
        var policy = new SafeTeleportService.Options(16, 2, 40, SafeTeleportService.Platform.STONE, false, true, 3);
        assertTrue(policy.permitsHeight(70, 68.5));
        assertTrue(policy.permitsHeight(70, 72.5));
        assertFalse(policy.permitsHeight(70, 67.5));
        assertFalse(policy.permitsHeight(70, 73));
        assertThrows(IllegalArgumentException.class, () -> new SafeTeleportService.Options(0, 33, 0, null, true, true, 0));
    }

    @Test void movementPolicyNeverCarriesWarmupAcrossWorlds() {
        var type = org.bukkit.World.class;
        var world = (org.bukkit.World) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, m, a) -> null);
        var start = new Location(world, 1, 64, 1);
        var target = new Location(world, 2, 64, 1);
        for (boolean cancel : new boolean[]{true, false}) {
            var wait = new TeleportWarmup(start, new SafeTeleportService.Options(0, 0, 10, null, cancel, true, 0));
            assertFalse(wait.moved(start));
            assertEquals(cancel, wait.moved(target));
            assertTrue(wait.moved(new Location(null, 1, 64, 1)));
        }
    }

    @Test void regionSearchDoesNotCheckPlayerAccessAndLateResultsCannotCommit() {
        var state = new SafeTeleportService.TeleportState();
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        var point = new org.bukkit.Location(null, 1, 70, 1);
        var old = state.begin((x, y, z) -> true, () -> checks.incrementAndGet() == 1);
        assertTrue(old.test(1, 70, 1));
        assertEquals(0, checks.get());
        var current = state.begin((x, y, z) -> y == 70, () -> checks.incrementAndGet() == 1);
        assertFalse(old.canCommit(point));
        assertFalse(current.canCommit(point.clone().add(0, 1, 0)));
        assertTrue(current.canCommit(point));
        assertEquals(1, checks.get());
        assertFalse(current.canCommit(point));
        assertTrue(current.test(1, 70, 1));
        assertTrue(current.current());
        state.detach();
        assertFalse(current.current());
        assertFalse(current.test(1, 70, 1));
        assertFalse(state.begin((x, y, z) -> true, () -> true).test(1, 70, 1));
    }
}
