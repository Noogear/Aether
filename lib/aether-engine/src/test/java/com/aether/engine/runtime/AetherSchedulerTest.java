package com.aether.engine.runtime;

import com.aether.core.kernel.ResourceScope;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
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
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class AetherSchedulerTest {
    @Test
    void repliesUseTheCapturedPlayerInlineWithoutLookingUpTheConnection() {
        var sent = new ArrayList<Component>();
        var original = proxy(Player.class, (p, method, args) -> {
            assertEquals("sendMessage", method.getName());
            sent.add((Component) args[0]);
            return null;
        });
        var scope = new ResourceScope(e -> { throw new AssertionError(e); });
        var scheduler = new AetherScheduler(proxy(Plugin.class, FAIL), scope);
        var reply = scheduler.replyTo(original);
        var message = Component.translatable("first");
        reply.accept(message);
        assertSame(message, sent.getFirst());
        scope.close();
        reply.accept(Component.text("late"));
        assertEquals(1, sent.size());
    }

    @Test
    void closingTheReplyRouteCannotCancelWorkOrStrandItsCompletion() {
        var scope = new ResourceScope(e -> { throw new AssertionError(e); });
        var scheduler = new AetherScheduler(proxy(Plugin.class, FAIL), scope);
        var lookup = new CompletableFuture<String>();
        var work = lookup.thenApply(Component::text);
        var terminal = work.thenAccept(scheduler.replyTo(proxy(ConsoleCommandSender.class, FAIL)));
        scope.close();
        lookup.complete("recorded");
        assertEquals(Component.text("recorded"), work.resultNow());
        assertNull(terminal.resultNow());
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
            assertNotNull(scheduler.replyTo(sender));
            assertEquals(1, calls.get());
            assertNotNull(scheduler.replyTo(proxy(ConsoleCommandSender.class, FAIL)));
            assertNotNull(scheduler.replyTo(proxy(Entity.class, FAIL)));
        }
    }

    private static final InvocationHandler FAIL = (p, method, args) -> { throw new AssertionError(method); };

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    @Test
    void dispatchRetiresOnlyUnclaimedTasksAndDetachesOnEveryExit() {
        var scope = new ResourceScope(e -> { throw new AssertionError(e); });
        var scheduler = new AetherScheduler(proxy(Plugin.class, FAIL), scope);
        var calls = new AtomicInteger();
        var rejected = scheduler.dispatch((run, retire) -> {
            throw new IllegalStateException("disabled");
        }, calls::incrementAndGet);
        assertTrue(rejected.isCancelled());
        assertEquals("disabled", rejected.handle((v, ex) -> ex.getCause().getMessage()).resultNow());
        Runnable[] queue = new Runnable[2];
        var task = scheduler.dispatch((run, retire) -> {
            queue[0] = run;
            queue[1] = retire;
        }, calls::incrementAndGet);
        queue[1].run();
        queue[0].run();
        assertTrue(task.isCancelled());
        assertEquals(0, calls.get());
        assertEquals(0, scope.size());
        var interrupted = scheduler.dispatch((run, retire) -> run.run(), () -> {
            throw new java.util.concurrent.CancellationException("already mutated");
        });
        assertFalse(interrupted.isCancelled());
        assertTrue(interrupted.isCompletedExceptionally());
        var stale = scheduler.dispatch((run, retire) -> queue[0] = run, calls::incrementAndGet);
        var committed = scheduler.dispatch((run, retire) -> run.run(), () -> {
            scope.close();
            return calls.incrementAndGet();
        });
        assertEquals(1, committed.resultNow());
        assertTrue(stale.isCancelled());
        queue[0].run();
        assertTrue(scheduler.dispatch((run, retire) -> fail(), calls::incrementAndGet).isCancelled());
        assertEquals(1, calls.get());
        assertEquals(0, scope.size());
    }

    @Test
    void delayedTasksDetachEvenWhenTheEntityRetiresBeforeBinding() {
        var calls = new AtomicInteger();
        var retired = new AtomicInteger();
        var cancels = new AtomicInteger();
        var scheduled = proxy(ScheduledTask.class, (p, method, args) -> {
            assertEquals("cancel", method.getName());
            cancels.incrementAndGet();
            return null;
        });
        var queue = new ArrayList<Runnable>();
        var dispatcher = proxy(EntityScheduler.class, (p, method, args) -> {
            assertEquals("runDelayed", method.getName());
            Runnable retire = (Runnable) args[2];
            if (queue.isEmpty()) retire.run();
            queue.add(retire);
            return scheduled;
        });
        var entity = proxy(Entity.class, (p, method, args) -> dispatcher);
        try (var scope = new ResourceScope(e -> { throw new AssertionError(e); })) {
            var scheduler = new AetherScheduler(proxy(Plugin.class, FAIL), scope);
            scheduler.deferOnEntity(entity, calls::incrementAndGet, retired::incrementAndGet);
            assertEquals(1, retired.get());
            assertEquals(0, scope.size());
            var pending = scheduler.deferOnEntity(entity, calls::incrementAndGet, retired::incrementAndGet);
            assertEquals(1, scope.size());
            pending.close();
            queue.forEach(Runnable::run);
            assertEquals(1, retired.get());
            assertEquals(0, calls.get());
            assertEquals(2, cancels.get());
            assertEquals(0, scope.size());
        }
    }
}
