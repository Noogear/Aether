package com.aether.engine.world;

import com.aether.engine.session.SessionRegistry;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class BorderServiceTest {
    @Test
    void onlyAcceptedWritesSuppressDuplicateUpdatesWithinOneSession() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        UUID id = UUID.randomUUID(), worldId = UUID.randomUUID();
        var world = (World) Proxy.newProxyInstance(World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> worldId);
        var player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getWorld" -> world;
                    default -> throw new AssertionError(method);
                });
        var ready = new AtomicBoolean();
        var writes = new AtomicInteger();
        try (var sessions = SessionRegistry.forStandalone()) {
            var borders = new BorderService(sessions, (target, display) ->
                    ready.get() && writes.incrementAndGet() > 1);
            sessions.attachSynthetic(id, worldId);
            Runnable show = () -> borders.show(player, 8, -8, 48, BorderService.Color.BLUE, 2, 5);
            show.run();
            assertEquals(0, writes.get());
            ready.set(true);
            show.run();
            show.run();
            show.run();
            assertEquals(2, writes.get());
            borders.show(player, 8, -8, 80, BorderService.Color.BLUE, 2, 5);
            assertEquals(3, writes.get());
            sessions.detachPlayer(id);
            sessions.attachSynthetic(id, worldId);
            borders.show(player, 8, -8, 80, BorderService.Color.BLUE, 2, 5);
            assertEquals(4, writes.get());
            ready.set(false);
            borders.clear(player);
            ready.set(true);
            borders.clear(player);
            borders.clear(player);
            assertEquals(5, writes.get());
        }
    }
}
