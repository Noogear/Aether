package com.aether.sky.addon.skyblock;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.api.SkyService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

final class ResetStatsTest {
    @Test
    void rejoinCannotInheritOldResultsAndClearCannotOvertakeAnIncrement() {
        var old = new CompletableFuture<Integer>();
        var increment = new CompletableFuture<Integer>();
        var clearGate = new CompletableFuture<Void>();
        var order = new java.util.ArrayList<String>();
        SkyService sky = (SkyService) Proxy.newProxyInstance(SkyService.class.getClassLoader(),
                new Class<?>[]{SkyService.class}, (p, method, args) -> {
                    if (method.getName().equals("onReady")) return (ResourceScope.Registration) () -> {};
                    order.add(method.getName());
                    return switch (method.getName()) {
                        case "playerStat" -> old;
                        case "incrementPlayerStat" -> increment;
                        case "clearPlayerStat" -> clearGate;
                        default -> throw new AssertionError(method);
                    };
                });
        try (var sessions = SessionRegistry.forStandalone();
             var scope = new ResourceScope(e -> { throw new AssertionError(e); })) {
            var stats = new ResetStats(sessions, sky, scope);
            UUID id = UUID.randomUUID();
            sessions.attachSynthetic(id, null);
            stats.read(id);
            sessions.detachPlayer(id);
            sessions.attachSynthetic(id, null);
            var reading = stats.increment(id);
            var clear = stats.clear(id);
            assertEquals(java.util.List.of("playerStat"), order);
            old.complete(7);
            assertEquals(0, stats.cached(id));
            assertFalse(clear.isDone());
            increment.complete(8);
            assertEquals(8, reading.resultNow());
            assertEquals(java.util.List.of("playerStat", "incrementPlayerStat", "clearPlayerStat"), order);
            assertEquals(8, stats.cached(id));
            clearGate.complete(null);
            assertEquals(0, clear.resultNow());
            assertEquals(0, stats.cached(id));
        }
    }

    @Test
    void failedLoginReadCanRetryWithoutDuplicatingOverlappingLoads() {
        var first = new CompletableFuture<Integer>();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var sky = (SkyService) Proxy.newProxyInstance(SkyService.class.getClassLoader(),
            new Class<?>[]{SkyService.class}, (p, method, args) -> switch (method.getName()) {
                case "onReady" -> (ResourceScope.Registration) () -> {};
                case "ready" -> true;
                case "playerStat" -> calls.incrementAndGet() == 1 ? first : CompletableFuture.completedFuture(7);
                default -> throw new AssertionError(method);
            });
        try (var sessions = SessionRegistry.forStandalone();
             var scope = new ResourceScope(e -> { throw new AssertionError(e); })) {
            var stats = new ResetStats(sessions, sky, scope);
            var session = sessions.attachSynthetic(UUID.randomUUID(), null);
            stats.onJoin(session, null);
            stats.onJoin(session, null);
            assertEquals(1, calls.get());
            first.completeExceptionally(new IllegalStateException("read failed"));
            assertEquals(0, stats.cached(session.playerId()));
            stats.onJoin(session, null);
            assertEquals(7, stats.cached(session.playerId()));
            assertEquals(2, calls.get());
        }
    }
}
