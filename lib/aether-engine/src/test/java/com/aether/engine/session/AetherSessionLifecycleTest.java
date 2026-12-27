package com.aether.engine.session;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.internal.SessionInternalAccess;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link SessionRegistry}, {@link SessionKeyRegistry}, dynamic slot expansion,
 * world-switch resets, scoped teardown, and ordered disconnect callbacks.
 */
final class AetherSessionLifecycleTest {

    @Test
    void lateQuitAndLatePublicationCannotDamageAReplacementSession() {
        UUID id = UUID.randomUUID();
        var world = new AtomicReference<>(UUID.randomUUID());
        var old = stubPlayer(id, world);
        var replacement = stubPlayer(id, world);
        var disposed = new ArrayList<String>();
        try (var registry = SessionRegistry.forStandalone()) {
            SessionKey<String> key = registry.keys().register("test:late", null, disposed::add, false);
            var stale = registry.attachPlayer(old);
            stale.set(key, "old");
            var active = registry.attachPlayer(replacement);
            active.set(key, "current");
            var ingress = registry.requireCapability(SessionInternalAccess.class);
            ingress.prebind(id, old, null, world.get());
            assertFalse(stale.matches(old, null));
            assertFalse(active.matches(old, null));
            assertFalse(active.matches(replacement, new Object()));
            assertTrue(active.matches(replacement, null));
            registry.onWorldChanged(old, world.get());
            assertSame(replacement, active.bukkitPlayer());
            assertNull(registry.findOnline(old));
            assertSame(active, registry.findOnline(replacement));
            assertNull(stale.onlinePlayer());
            registry.detachPlayer(old);
            assertSame(active, registry.find(id));
            stale.getAndSet(key, "late");
            assertNull(stale.get(key));
            assertEquals(List.of("old", "late"), disposed);
            assertEquals("current", active.get(key));
        }
    }

    @Test
    void managesSlotCrudGrowthAndUpdateReturnsNextValue() {
        try (SessionRegistry registry = SessionRegistry.forStandalone()) {
            SessionKey<String> primary = registry.keys().register("test:primary", s -> "init", null, false);
            assertThrows(IllegalStateException.class,
                    () -> registry.keys().register("test:primary", null, null, false));

            UUID playerId = UUID.randomUUID();
            AetherSession session = registry.attachSynthetic(playerId, UUID.randomUUID());
            List<SessionKey<Integer>> extraKeys = new ArrayList<>();
            for (int i = 0; i < 80; i++) {
                extraKeys.add(registry.keys().register("test:slot_" + i, null, null, false));
            }
            assertNull(session.get(extraKeys.getLast()));
            assertNull(session.get(primary));
            assertEquals("init", session.getOrCreate(primary));
            session.set(primary, "v1");
            assertEquals("v1", session.get(primary));

            assertEquals("v1", session.getAndSet(primary, "v1b"));
            assertEquals("v1b", session.get(primary));
            assertFalse(session.remove(primary, "wrong"));
            assertEquals("v1b", session.get(primary));

            String updated = session.update(primary, cur -> cur + "->v2");
            assertEquals("v1b->v2", updated);
            assertEquals("v1b->v2", session.get(primary));

            for (int i = 0; i < extraKeys.size(); i++) {
                session.set(extraKeys.get(i), i * 10);
            }
            for (int i = 0; i < extraKeys.size(); i++) {
                assertEquals(i * 10, session.get(extraKeys.get(i)));
            }

            var last = extraKeys.getLast();
            assertEquals(790, session.getAndSet(last, 42));
            var incremented = session.update(last, value -> value + 1);
            assertEquals(43, incremented);
            assertTrue(session.remove(last, incremented));
            assertNull(session.get(last));
            assertEquals(310, session.get(extraKeys.get(31)));
            assertTrue(session.remove(primary, updated));
            assertNull(session.get(primary));
            assertNull(session.remove(primary));
        }
    }

    @Test
    void resetsOnlyMarkedSlotsOnWorldSwitchAndDetachesOrderedOnQuit() {
        List<String> events = new ArrayList<>();
        UUID worldA = UUID.randomUUID();
        UUID worldB = UUID.randomUUID();
        UUID playerId = UUID.randomUUID();
        AtomicReference<UUID> activeWorld = new AtomicReference<>(worldA);
        Player player = stubPlayer(playerId, activeWorld);

        try (SessionRegistry registry = SessionRegistry.forStandalone()) {
            SessionKey<String> persistent = registry.keys().register(
                    "test:persistent", null, v -> events.add("detach:persistent:" + v), false
            );
            SessionKey<String> worldScoped = registry.keys().register(
                    "test:world_scoped", null, v -> events.add("detach:world:" + v), true
            );

            registry.addListener(new SessionListener() {
                @Override
                public void onJoin(AetherSession session, Player p) {
                    events.add("join:" + p.getUniqueId());
                }

                @Override
                public void onWorldSwitch(AetherSession session, Player p, UUID prev, UUID next) {
                    events.add("world:" + (prev.equals(worldA) && next.equals(worldB)));
                }

                @Override
                public void onQuit(AetherSession session) {
                    events.add("quit:" + session.playerId());
                }
            });

            registry.requireCapability(SessionInternalAccess.class).prebind(playerId, player, null, worldA);
            assertTrue(events.isEmpty());
            assertSame(player, registry.require(playerId).bukkitPlayer());
            assertNull(registry.onlinePlayer(playerId));
            assertNull(registry.findOnline(player));
            AetherSession session = registry.attachPlayer(player);
            assertSame(player, registry.onlinePlayer(playerId));
            assertSame(session, registry.attachPlayer(player));
            assertEquals(List.of("join:" + playerId), events);
            assertEquals(1, registry.onlineSnapshot().length);
            assertSame(session, registry.onlineSnapshot()[0]);

            session.set(persistent, "keep");
            session.set(worldScoped, "reset");

            activeWorld.set(worldB);
            registry.onWorldChanged(player, worldA);
            assertEquals("keep", session.get(persistent));
            assertNull(session.get(worldScoped));
            assertEquals(worldB, session.clientWorldId());
            assertTrue(events.contains("detach:world:reset"));
            assertTrue(events.contains("world:true"));

            session.set(worldScoped, "again");
            events.clear();
            registry.detachPlayer(playerId);

            assertEquals(0, registry.onlineSnapshot().length);
            assertNull(registry.find(playerId));
            assertEquals(
                    List.of("detach:persistent:keep", "detach:world:again", "quit:" + playerId),
                    events
            );
        }
    }

    @Test
    void closingResourceScopeUnregistersKeyAndDetachesLiveSessions() {
        AtomicInteger detached = new AtomicInteger();
        try (SessionRegistry registry = SessionRegistry.forStandalone()) {
            AetherSession s1 = registry.attachSynthetic(UUID.randomUUID(), UUID.randomUUID());
            AetherSession s2 = registry.attachSynthetic(UUID.randomUUID(), UUID.randomUUID());

            ResourceScope scope = new ResourceScope(ex -> {
                throw new AssertionError(ex);
            });
            SessionKey<String> scoped = registry.keys().register(
                    "test:scoped", null, v -> detached.incrementAndGet(), false, scope
            );
            s1.set(scoped, "a");
            s2.set(scoped, "b");

            scope.close();
            assertEquals(2, detached.get());
            assertNull(s1.get(scoped));
            assertNull(s2.get(scoped));
            assertNotNull(registry.find(s1.playerId()));
        }
    }

    private static Player stubPlayer(UUID playerId, AtomicReference<UUID> worldIdRef) {
        World world = (World) Proxy.newProxyInstance(
                World.class.getClassLoader(),
                new Class<?>[]{World.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUID" -> worldIdRef.get();
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> playerId;
                    case "getWorld" -> world;
                    case "locale" -> Locale.US;
                    case "getEntityId" -> 42;
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }
}
