package com.aether.sky.app.ui;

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
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Manages per-island team chat channels and admin spy mode over {@link SessionRegistry}. */
final class TeamChatListener implements Listener {
    private static final class TeamFlags {
        final UUID id;
        volatile @Nullable UUID channel;
        TeamFlags(AetherSession session) { id = session.playerId(); }

        synchronized boolean clear(UUID selected) {
            if (channel != selected) return false;
            channel = null;
            return true;
        }

        synchronized boolean toggle(UUID selected) {
            channel = selected.equals(channel) ? null : selected;
            return channel != null;
        }
    }

    private final Map<UUID, TeamFlags> spies = new ConcurrentHashMap<>();
    private final SkyService sky;
    private final BooleanSupplier enabled, includeCoop;
    private final SessionRegistry sessions;
    private SessionKey<TeamFlags> flagsKey;

    TeamChatListener(SkyService sky, SessionRegistry sessions, BooleanSupplier enabled, BooleanSupplier includeCoop) {
        this.sky = sky;
        this.enabled = enabled;
        this.includeCoop = includeCoop;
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
        var session = sessions.findOnline(player);
        if (session == null) throw new SkyProblem("errors.online");
        var flags = session.getOrCreate(flagsKey);
        UUID selected = flags.channel;
        if (text.isBlank() && selected != null) {
            if (flags.clear(selected)) player.sendMessage(sky.message("team-chat", sky.message("no")));
            return;
        }
        var explicit = explicitChannel(text);
        if (explicit != null) {
            selected = explicit;
            text = text.substring(37).stripLeading();
        }
        Island island = channel(session.playerId(), selected);
        if (island == null) throw new SkyProblem("errors.membership");
        if (text.isBlank()) {
            player.sendMessage(sky.message("team-chat", sky.message(flags.toggle(island.id()) ? "yes" : "no")));
        } else if (!send(player, island, Component.text(text))) {
            throw new SkyProblem("errors.membership");
        }
    }

    private static @Nullable UUID explicitChannel(String text) {
        if (!text.startsWith("@") || text.length() != 37 && text.indexOf(' ') != 37) return null;
        try {
            return UUID.fromString(text.substring(1, 37));
        } catch (IllegalArgumentException invalid) {
            throw new SkyProblem("errors.invalid");
        }
    }

    private @Nullable Island channel(UUID id, @Nullable UUID selected) {
        Island own = sky.member(id);
        if (own != null && (selected == null || own.id().equals(selected))) return own;
        if (!includeCoop.getAsBoolean()) return null;
        Island current = selected == null ? sky.currentIsland(id) : sky.island(selected);
        return current != null && sky.trusted(current.id(), id) ? current : null;
    }

    private boolean send(Player player, Island island, Component message) {
        var members = sky.members(island.id());
        boolean coop = includeCoop.getAsBoolean();
        if (!members.contains(player.getUniqueId()) && !(coop && sky.trusted(island.id(), player.getUniqueId()))) return false;
        var label = island.displayName();
        if (coop) label = label.clickEvent(ClickEvent.suggestCommand(sky.commands().command("chat", "@" + island.id()) + " "));
        Component line = sky.message("chat", sky.message("team"), label, player.getName()).append(message);
        var deliver = Audiences.sendingMessage(line);
        for (UUID id : members) {
            var session = sessions.find(id);
            if (session == null || !island.sameIsland(sky.member(id))) continue;
            var receiver = session.onlinePlayer();
            if (receiver != null && sessions.find(id) == session) deliver.accept(receiver);
        }
        if (coop) sendToCollaborators(island, members, deliver);
        if (!spies.isEmpty()) {
            var spy = sky.message("spy-format", island.displayName(), player.getName()).append(message);
            sendToSpies(island.id(), members, coop, Audiences.sendingMessage(spy));
        }
        return true;
    }

    private void sendToCollaborators(Island island, Set<UUID> members, Consumer<? super Player> deliver) {
        for (UUID id : sky.collaborators(island.id())) {
            if (members.contains(id) || !sky.trusted(island.id(), id)) continue;
            var session = sessions.find(id);
            var receiver = session == null ? null : session.onlinePlayer();
            if (receiver != null && sessions.find(id) == session) deliver.accept(receiver);
        }
    }

    private void sendToSpies(UUID island, Set<UUID> members, boolean coop, Consumer<? super Player> deliver) {
        for (var flags : spies.values()) {
            if (members.contains(flags.id) || coop && sky.trusted(island, flags.id)) continue;
            var session = sessions.find(flags.id);
            if (session == null || session.get(flagsKey) != flags) continue;
            var receiver = session.onlinePlayer();
            if (receiver != null && receiver.hasPermission("aethersky.spy") && receiver.hasPermission("aethersky.admin")
                    && sessions.find(flags.id) == session) deliver.accept(receiver);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onAsyncChat(AsyncChatEvent event) {
        Player player = event.getPlayer();
        AetherSession s = sessions.findOnline(player);
        if (s == null) return;
        TeamFlags f = s.get(flagsKey);
        UUID selected = f == null ? null : f.channel;
        if (selected == null) return;
        // Never publish the private message that discovered the revoked channel.
        event.setCancelled(true);
        Island island = enabled.getAsBoolean() && player.hasPermission("aethersky.use")
                ? channel(s.playerId(), selected) : null;
        if (sessions.findOnline(player) != s || f.channel != selected) return;
        if ((island == null || !send(player, island, event.message())) && f.clear(selected)) {
            player.sendMessage(sky.message("team-chat-ended"));
        }
    }
}
