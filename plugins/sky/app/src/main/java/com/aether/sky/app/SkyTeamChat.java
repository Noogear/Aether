package com.aether.sky.app;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyCommandRegistry;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyService;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.audience.Audiences;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Manages per-island team chat channels and admin spy mode over {@link SessionRegistry}. */
final class SkyTeamChat implements Listener {
    private static final class TeamFlags {
        final UUID id;
        volatile boolean chatting;
        TeamFlags(AetherSession session) { id = session.playerId(); }
    }

    private final Map<UUID, TeamFlags> spies = new ConcurrentHashMap<>();
    private final SkyService sky;
    private final BooleanSupplier enabled;
    private final SessionRegistry sessions;
    private SessionKey<TeamFlags> flagsKey;

    SkyTeamChat(SkyService sky, SessionRegistry sessions, BooleanSupplier enabled) {
        this.sky = sky;
        this.enabled = enabled;
        this.sessions = sessions;
    }

    void install(SkyCommandRegistry cmd, ResourceScope scope) {
        flagsKey = sessions.keys().register("aethersky:team_flags", TeamFlags::new,
                flags -> spies.remove(flags.id, flags), false, scope);
        cmd.player("chat", this::chat);
        cmd.admin("spy", (sender, arg) -> {
            if (!(sender instanceof Player p) || !p.hasPermission("aethersky.spy")) throw new SkyProblem("errors.command");
            TeamFlags flags = sessions.require(p.getUniqueId()).getOrCreate(flagsKey);
            boolean spying = !spies.remove(flags.id, flags);
            if (spying) spies.put(flags.id, flags);
            p.sendMessage(sky.message("spy", sky.message(spying ? "yes" : "no")));
        });
    }

    private void chat(Player player, String text) {
        if (!enabled.getAsBoolean()) throw new SkyProblem("errors.chat");
        Island island = sky.member(player.getUniqueId());
        if (island == null) throw new SkyProblem("errors.membership");
        if (text.isBlank()) {
            TeamFlags flags = sessions.require(player.getUniqueId()).getOrCreate(flagsKey);
            flags.chatting = !flags.chatting;
            player.sendMessage(sky.message("team-chat", sky.message(flags.chatting ? "yes" : "no")));
        } else {
            send(player, island, Component.text(text));
        }
    }

    private void send(Player player, Island island, Component message) {
        Component line = sky.message("chat", sky.message("team"), island.name(), player.getName()).append(message);
        var deliver = Audiences.sendingMessage(line);
        var members = sky.members(island.id());
        if (!members.contains(player.getUniqueId())) return;
        for (UUID id : members) {
            var session = sessions.find(id);
            if (session == null || !island.sameIsland(sky.member(id))) continue;
            var receiver = session.bukkitPlayer();
            if (receiver != null && sessions.find(id) == session) deliver.accept(receiver);
        }
        sendToSpies(members, deliver);
    }

    private void sendToSpies(Set<UUID> members, Consumer<? super Player> deliver) {
        for (var flags : spies.values()) {
            if (members.contains(flags.id)) continue;
            var session = sessions.find(flags.id);
            if (session == null || session.get(flagsKey) != flags) continue;
            var receiver = session.bukkitPlayer();
            if (receiver != null && receiver.hasPermission("aethersky.spy") && receiver.hasPermission("aethersky.admin")
                    && sessions.find(flags.id) == session) deliver.accept(receiver);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void teamChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        AetherSession s = sessions.find(player.getUniqueId());
        if (s == null || s.bukkitPlayer() != player) return;
        TeamFlags f = s.get(flagsKey);
        if (f == null || !f.chatting) return;
        event.setCancelled(true);
        Island island = sky.member(s.playerId());
        if (island != null && enabled.getAsBoolean() && player.hasPermission("aethersky.use")) {
            send(player, island, event.message());
        }
    }
}
