package com.aether.engine.runtime;

import com.aether.core.kernel.ResourceScope;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class AetherSchedulerTest {
    @Test
    void terminalFeedbackIsInlineOnlyForTheOriginalConnection() {
        var online = new AtomicReference<Player>();
        var sent = new AtomicInteger();
        var id = UUID.randomUUID();
        var server = proxy(Server.class, (p, method, args) -> {
            assertEquals("getPlayer", method.getName());
            assertEquals(id, args[0]);
            return online.get();
        });
        InvocationHandler connection = (p, method, args) -> switch (method.getName()) {
            case "getServer" -> server;
            case "getUniqueId" -> id;
            default -> throw new AssertionError(method);
        };
        var original = proxy(Player.class, connection);
        try (var scope = new ResourceScope(e -> { throw new AssertionError(e); })) {
            var scheduler = new AetherScheduler(proxy(Plugin.class, FAIL), scope);
            var replies = scheduler.replies(original);
            online.set(original);
            replies.execute(sent::incrementAndGet);
            assertEquals(1, sent.get());
            online.set(null);
            replies.execute(sent::incrementAndGet);
            online.set(proxy(Player.class, connection));
            replies.execute(sent::incrementAndGet);
            assertEquals(1, sent.get());
            scheduler.replies(online.get()).execute(sent::incrementAndGet);
            assertEquals(2, sent.get());
        }
    }

    @Test
    void nonPlayerRoutesCaptureBlockCoordinatesBeforeTheAsyncOperation() {
        var calls = new AtomicInteger();
        var world = proxy(World.class, FAIL);
        var block = proxy(Block.class, (p, method, args) -> switch (method.getName()) {
            case "getWorld" -> world;
            case "getX", "getZ" -> -17;
            default -> throw new AssertionError(method);
        });
        var sender = proxy(BlockCommandSender.class, (p, method, args) -> {
            assertEquals("getBlock", method.getName());
            calls.incrementAndGet();
            return block;
        });
        try (var scope = new ResourceScope(e -> { throw new AssertionError(e); })) {
            var scheduler = new AetherScheduler(proxy(Plugin.class, FAIL), scope);
            assertNotNull(scheduler.replies(sender));
            assertEquals(1, calls.get());
            assertNotNull(scheduler.replies(proxy(ConsoleCommandSender.class, FAIL)));
            assertNotNull(scheduler.replies(proxy(Entity.class, FAIL)));
        }
    }

    private static final InvocationHandler FAIL = (p, method, args) -> { throw new AssertionError(method); };

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
