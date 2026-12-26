package com.aether.sky.app;

import com.aether.core.kernel.ResourceScope;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionKey;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.permission.PermissionService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;


/** Manages per-island team chat channels and admin spy mode over {@link SessionRegistry}. */
final class SkyTeamChat implements Listener {
    private static final class TeamFlags {
        volatile boolean chatting;
        volatile boolean spying;
    }

    private final SkyRuntime sky;
    private final SessionRegistry sessions;
    private final PermissionService permissions;
    private SessionKey<TeamFlags> flagsKey;

    SkyTeamChat(SkyRuntime sky, SessionRegistry sessions, PermissionService permissions) {
        this.sky = sky;
        this.sessions = sessions;
        this.permissions = permissions;
    }

    void install(SkyCommands cmd, ResourceScope scope) {
        flagsKey = sessions.keys().register("aethersky:team_flags", ignored -> new TeamFlags(), null, false, scope);
        cmd.player("chat", this::chat);
        cmd.admin("spy", (sender, arg) -> {
            if (!(sender instanceof Player p) || !p.hasPermission("aethersky.spy")) throw new SkyProblem("errors.command");
            TeamFlags flags = sessions.require(p.getUniqueId()).getOrCreate(flagsKey);
            flags.spying = !flags.spying;
            p.sendMessage(sky.message(p, "spy", sky.text(p, flags.spying ? "yes" : "no")));
        });
    }

    private void chat(Player player, String text) {
        if (!sky.config.chat()) throw new SkyProblem("errors.chat");
        sky.commands.island(player);
        if (text.isBlank()) {
            TeamFlags flags = sessions.require(player.getUniqueId()).getOrCreate(flagsKey);
            flags.chatting = !flags.chatting;
            player.sendMessage(sky.message(player, "team-chat", sky.text(player, flags.chatting ? "yes" : "no")));
        } else {
            send(player, Component.text(text));
        }
    }

    private void send(Player player, Component message) {
        Island island = sky.member(player.getUniqueId());
        if (island == null) return;
        var members = sky.members(island.id());
        String sender = player.getName();
        for (AetherSession session : sessions.onlineSnapshot()) {
            Player receiver = session.bukkitPlayer();
            if (receiver == null) continue;
            boolean member = members.contains(session.playerId());
            TeamFlags flags = session.get(flagsKey);
            if (!member && (flags == null || !flags.spying)) continue;
            sky.plugin.scheduler().runOnEntity(receiver, () -> {
                if (sessions.find(session.playerId()) != session) return;
                if (!island.sameIsland(sky.member(session.playerId())) && !canSpy(receiver, session)) return;
                String label = sky.text(receiver, "team");
                receiver.sendMessage(sky.message(receiver, "chat", label, island.name(), sender).append(message));
            }, null);
        }
    }

    private boolean canSpy(Player receiver, AetherSession session) {
        TeamFlags flags = session.get(flagsKey);
        return flags != null && flags.spying && permissions.hasPermission(receiver, "aethersky.spy")
                && permissions.hasPermission(receiver, "aethersky.admin");
    }

    @EventHandler(ignoreCancelled = true)
    public void teamChat(AsyncChatEvent event) {
        AetherSession s = sessions.find(event.getPlayer().getUniqueId());
        TeamFlags f = s == null ? null : s.get(flagsKey);
        if (f == null || !f.chatting) return;
        event.setCancelled(true);
        send(event.getPlayer(), event.message());
    }
}
