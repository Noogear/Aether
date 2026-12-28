package com.aether.sky.app.ui;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyCommandRegistry;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.chat.SignedMessage;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentLike;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;

final class TeamChatListenerTest {
    @Test
    @SuppressWarnings("unchecked")
    void asyncDeliveryUsesLiveMembershipPermissionsAndSessionsExactlyOnce() {
        var commands = new HashMap<String, BiConsumer<Player, String>>();
        var registry = proxy(SkyCommandRegistry.class, (p, method, args) -> {
            if (method.getName().equals("command")) return "/is " + args[0] + " " + args[1];
            commands.put((String) args[0], (BiConsumer<Player, String>) args[1]);
            return null;
        });
        var sessions = new SessionRegistry();
        var out = new ArrayList<Component>();
        var access = new HashSet<>(Set.of("aethersky.use"));
        var sender = player(UUID.randomUUID(), access, out);
        var inbox = new ArrayList<Component>();
        var grants = new HashSet<>(Set.of("aethersky.spy", "aethersky.admin"));
        var spy = player(UUID.randomUUID(), grants, inbox);
        sessions.attachPlayer(sender);
        sessions.attachPlayer(spy);
        var island = new Island(UUID.randomUUID(), sender.getUniqueId(), "demo",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 7);
        var helpers = new HashSet<UUID>();
        var members = new HashSet<>(Set.of(sender.getUniqueId(), spy.getUniqueId()));
        var other = new java.util.concurrent.atomic.AtomicReference<Island>();
        var sky = proxy(SkyService.class, (p, method, args) -> switch (method.getName()) {
            case "members" -> Set.copyOf(members);
            case "collaborators" -> Set.copyOf(helpers);
            case "commands" -> registry;
            case "island" -> args[0].equals(island.id()) ? island : null;
            case "currentIsland" -> other.get() == null ? island : other.get();
            case "trusted" -> helpers.contains(args[1]);
            case "member" -> members.contains(args[0]) ? island : other.get();
            case "message" -> Component.translatable((String) args[0]);
            default -> throw new AssertionError(method);
        });
        var enabled = new AtomicBoolean(true);
        try (var scope = new ResourceScope(error -> { throw new AssertionError(error); })) {
            var coop = new AtomicBoolean();
            var listener = new TeamChatListener(sky, sessions, enabled::get, coop::get);
            listener.install(registry, scope);
            commands.get("spy").accept(spy, "");
            inbox.clear();
            Runnable chat = () -> commands.get("chat").accept(sender, "hi");
            CompletableFuture.runAsync(chat).join();
            assertEquals(1, inbox.size());
            assertSame(out.getFirst(), inbox.getFirst());
            members.remove(spy.getUniqueId());
            chat.run();
            assertEquals(2, inbox.size());
            assertEquals("spy-format", ((net.kyori.adventure.text.TranslatableComponent) inbox.getLast()).key());
            grants.remove("aethersky.admin");
            chat.run();
            grants.add("aethersky.admin");
            grants.remove("aethersky.spy");
            chat.run();
            assertEquals(2, inbox.size());
            grants.add("aethersky.spy");
            sessions.attachPlayer(player(spy.getUniqueId(), grants, inbox));
            chat.run();
            assertEquals(2, inbox.size());
            assertEquals(5, out.size());
            commands.get("chat").accept(sender, "");
            out.clear();
            var cancelled = new AtomicBoolean(true);
            Runnable event = () -> {
                var body = Component.text("private");
                var e = new AsyncChatEvent(true, sender, Set.of(), ChatRenderer.defaultRenderer(),
                        body, body, SignedMessage.system("private", body));
                listener.onAsyncChat(e);
                assertEquals(cancelled.get(), e.isCancelled());
            };
            CompletableFuture.runAsync(event).join();
            assertEquals(1, out.size());
            access.clear();
            event.run();
            assertEquals("team-chat-ended", ((net.kyori.adventure.text.TranslatableComponent) out.removeLast()).key());
            cancelled.set(false);
            event.run();
            access.add("aethersky.use");
            commands.get("chat").accept(sender, "");
            out.removeLast();
            cancelled.set(true);
            enabled.set(false);
            event.run();
            assertEquals("team-chat-ended", ((net.kyori.adventure.text.TranslatableComponent) out.removeLast()).key());
            cancelled.set(false);
            event.run();
            assertEquals("errors.chat", assertThrows(SkyProblem.class, chat::run).key());
            enabled.set(true);
            commands.get("chat").accept(sender, "");
            out.removeLast();
            cancelled.set(true);
            members.clear();
            event.run();
            assertEquals("team-chat-ended", ((net.kyori.adventure.text.TranslatableComponent) out.removeLast()).key());
            cancelled.set(false);
            assertEquals(1, out.size());
            assertEquals("errors.membership", assertThrows(SkyProblem.class, chat::run).key());
            helpers.add(sender.getUniqueId());
            coop.set(true);
            chat.run();
            assertEquals(2, out.size());
            members.add(spy.getUniqueId());
            helpers.add(spy.getUniqueId());
            other.set(new Island(UUID.randomUUID(), sender.getUniqueId(), "elsewhere", island.area(), "classic", 1));
            commands.get("chat").accept(sender, "@" + island.id() + " reply");
            assertEquals(3, out.size());
            assertThrows(SkyProblem.class, () -> commands.get("chat").accept(sender, "@" + UUID.randomUUID() + " hidden"));
            commands.get("chat").accept(sender, "@" + island.id());
            out.removeLast();
            cancelled.set(true);
            helpers.clear();
            event.run();
            assertEquals("team-chat-ended", ((net.kyori.adventure.text.TranslatableComponent) out.removeLast()).key());
            cancelled.set(false);
            other.set(null);
            assertThrows(SkyProblem.class, chat::run);
            members.add(sender.getUniqueId());
            event.run();
            assertEquals(3, out.size());
        }
    }

    @Test
    void confirmationsAreSingleUseAndRevocationIsEffectiveAtSubmit() {
        var sessions = new SessionRegistry();
        var grants = new HashSet<>(Set.of("aethersky.use"));
        var viewer = player(UUID.randomUUID(), grants, new ArrayList<>());
        sessions.attachPlayer(viewer);
        var session = sessions.require(viewer.getUniqueId());
        var coin = com.aether.gameplay.economy.CurrencyId.COINS;
        try (var scope = new ResourceScope(error -> { throw new AssertionError(error); })) {
            var key = sessions.keys().<CommandConfirmations.Pending>register("sky:prompt", null, null, false, scope);
            var admin = new CommandConfirmations.Pending(null, true, coin, "new", 10, ignored -> fail());
            session.set(key, admin);
            assertThrows(SkyProblem.class, () -> CommandConfirmations.consume(session, key, "old"));
            assertSame(admin, CommandConfirmations.consume(session, key, "new"));
            assertThrows(SkyProblem.class, () -> CommandConfirmations.consume(session, key, "new"));
            assertThrows(SkyProblem.class, () -> admin.validate(viewer, null, coin, 9));
            grants.add("aethersky.admin");
            admin.validate(viewer, null, coin, 9);
            assertThrows(SkyProblem.class, () -> admin.validate(viewer, null, coin, 10));
            var own = UUID.randomUUID();
            var normal = new CommandConfirmations.Pending(own, false, coin, "t", 20, ignored -> fail());
            normal.validate(viewer, own, coin, 10);
            assertThrows(SkyProblem.class, () -> normal.validate(viewer, null, coin, 10));
            grants.remove("aethersky.use");
            assertThrows(SkyProblem.class, () -> normal.validate(viewer, own, coin, 10));
        }
    }

    private static Player player(UUID id, Set<String> grants, List<Component> received) {
        return proxy(Player.class, (p, method, args) -> switch (method.getName()) {
            case "getUniqueId" -> id;
            case "getWorld" -> null;
            case "getName" -> "Player";
            case "hasPermission" -> grants.contains(args[0]);
            case "sendMessage" -> { received.add(((ComponentLike) args[0]).asComponent()); yield null; }
            default -> throw new AssertionError(method);
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    @Test void explicitFlightPreferencesAreIdempotent() {
        for (boolean previous : new boolean[]{true, false}) {
            assertTrue(IslandSettingsCommands.flightPreference("on", previous));
            assertFalse(IslandSettingsCommands.flightPreference("OFF", previous));
            assertEquals(!previous, IslandSettingsCommands.flightPreference("", previous));
        }
        assertThrows(SkyProblem.class, () -> IslandSettingsCommands.flightPreference("on off", false));
    }
}
