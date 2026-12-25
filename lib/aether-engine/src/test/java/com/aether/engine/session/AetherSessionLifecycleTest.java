package com.aether.engine.session;

import com.aether.core.kernel.ResourceScope;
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
    void managesSlotCrudGrowthAndUpdateReturnsNextValue() {
        try (SessionRegistry registry = SessionRegistry.forStandalone()) {
            SessionKey<String> primary = registry.keys().register("test:primary", s -> "init", null, false);
            assertThrows(IllegalStateException.class,
                    () -> registry.keys().register("test:primary", null, null, false));

            List<SessionKey<Integer>> extraKeys = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                extraKeys.add(registry.keys().register("test:slot_" + i, null, null, false));
            }

            UUID playerId = UUID.randomUUID();
            AetherSession session = registry.attachSynthetic(playerId, UUID.randomUUID());
            assertEquals(AetherSession.ProtocolPhase.PLAY, session.phase());
            assertFalse(session.isDisconnected());

            assertNull(session.get(primary));
            assertEquals("init", session.getOrCreate(primary));
            session.set(primary, "v1");
            assertEquals("v1", session.get(primary));

            String updated = session.update(primary, cur -> cur + "->v2");
            assertEquals("v1->v2", updated);
            assertEquals("v1->v2", session.get(primary));

            for (int i = 0; i < extraKeys.size(); i++) {
                session.set(extraKeys.get(i), i * 10);
            }
            for (int i = 0; i < extraKeys.size(); i++) {
                assertEquals(i * 10, session.get(extraKeys.get(i)));
            }

            assertEquals("v1->v2", session.remove(primary));
            assertNull(session.get(primary));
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
                    events.add("quit:" + session.phase());
                }
            });

            AetherSession session = registry.attachPlayer(player);
            assertEquals(1, registry.onlineCount());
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

            assertEquals(0, registry.onlineCount());
            assertEquals(0, registry.onlineSnapshot().length);
            assertTrue(session.isDisconnected());
            assertEquals(AetherSession.ProtocolPhase.CLOSED, session.phase());
            assertNull(registry.find(playerId));
            assertEquals(
                    List.of("detach:persistent:keep", "detach:world:again", "quit:CLOSED"),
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
            assertNull(registry.keys().find(scoped.id()));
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
