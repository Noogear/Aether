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
        Island island = channel(player.getUniqueId());
        if (island == null) throw new SkyProblem("errors.membership");
        if (text.isBlank()) {
            TeamFlags flags = sessions.require(player.getUniqueId()).getOrCreate(flagsKey);
            flags.channel = flags.channel == null ? island.id() : null;
            player.sendMessage(sky.message("team-chat", sky.message(flags.channel != null ? "yes" : "no")));
        } else {
            send(player, island, Component.text(text));
        }
    }

    private @Nullable Island channel(UUID id) {
        Island own = sky.member(id);
        if (own != null || !includeCoop.getAsBoolean()) return own;
        Island current = sky.currentIsland(id);
        return current != null && sky.trusted(current.id(), id) ? current : null;
    }

    private void send(Player player, Island island, Component message) {
        Component line = sky.message("chat", sky.message("team"), island.displayName(), player.getName()).append(message);
        var deliver = Audiences.sendingMessage(line);
        var members = sky.members(island.id());
        boolean coop = includeCoop.getAsBoolean();
        if (!members.contains(player.getUniqueId()) && !(coop && sky.trusted(island.id(), player.getUniqueId()))) return;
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
    }

    private void sendToCollaborators(Island island, Set<UUID> members, Consumer<? super Player> deliver) {
        for (UUID id : sky.collaborators(island.id())) {
            if (members.contains(id) || !sky.trusted(island.id(), id)) continue;
            var receiver = sessions.onlinePlayer(id);
            if (receiver != null) deliver.accept(receiver);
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
        event.setCancelled(true);
        Island island = channel(s.playerId());
        if (island == null || !selected.equals(island.id())) {
            f.channel = null;
            player.sendMessage(sky.message("team-chat", sky.message("no")));
            return;
        }
        if (enabled.getAsBoolean() && player.hasPermission("aethersky.use")) {
            send(player, island, event.message());
        }
    }
}
