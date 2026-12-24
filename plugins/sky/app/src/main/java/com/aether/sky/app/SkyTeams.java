package com.aether.sky.app;

import com.aether.sky.api.SkyProblem;
import com.aether.core.math.UnitParser;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyChangeEvent.Kind;
import com.aether.sky.domain.CoopExpirations.Grant;
import com.aether.sky.domain.RoleLadder;
import com.aether.sky.domain.TriStateBitSet;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

final class SkyTeams implements Listener {
    private record Invitation(UUID sender, long until) {}
    private final Cache<UUID, ConcurrentHashMap<UUID, Invitation>> invitations =
            Caffeine.newBuilder().maximumSize(10_000).expireAfterAccess(Duration.ofMinutes(5)).build();
    private final Set<UUID> chatting = ConcurrentHashMap.newKeySet();
    private final Set<UUID> spying = ConcurrentHashMap.newKeySet();
    private final SkyRuntime sky;

    SkyTeams(SkyRuntime sky) { this.sky = sky; }

    void install(SkyCommands cmd) {
        cmd.player("invite", this::invite);
        cmd.player("accept", (p, arg) -> answer(p, arg, true));
        cmd.player("deny", (p, arg) -> answer(p, arg, false));
        cmd.player("visit", this::visit);
        cmd.player("leave", this::leave);
        cmd.player("chat", this::chat);
        cmd.admin("spy", (p, arg) -> {
            if (!p.hasPermission("aethersky.spy")) throw new SkyProblem("errors.command");
            if (!spying.add(p.getUniqueId())) spying.remove(p.getUniqueId());
            p.sendMessage(sky.text(p, "spy", sky.text(p, spying.contains(p.getUniqueId()) ? "yes" : "no")));
        });
        for (String action : List.of("kick", "ban", "unban", "coop", "uncoop", "expel", "transfer", "role")) {
            cmd.player(action, (p, arg) -> target(p, action, arg));
        }
    }

    void invite(Player actor, String name) {
        if (name.isBlank()) {
            sky.menus.open(actor, "invite");
            return;
        }
        Player player = Bukkit.getPlayerExact(name);
        if (player == null || !sky.plugin.get(PlayerVisibilityService.class).canSee(actor, player)) throw new SkyProblem("errors.online");
        UUID target = player.getUniqueId(), sender = actor.getUniqueId();
        IslandData d = sky.commands.require(actor, "invite");
        if (sky.member(target) != null || d.bans.contains(target)) throw new SkyProblem("errors.invite-blocked");
        var inbox = invitations.get(target, ignored -> new ConcurrentHashMap<>());
        inbox.put(d.id, new Invitation(sender, System.currentTimeMillis() + 300_000));
        sky.plugin.scheduler().runAsyncDelayed(300_001, () -> sky.presence.refresh(d.id));
        String id = d.id.toString();
        player.sendMessage(Component.text(sky.text(player, "invite", actor.getName(), d.name))
                .append(sky.commands.link(player, sky.text(player, "accept"), "accept", id)).append(sky.commands.link(player, sky.text(player, "deny"), "deny", id))
                .append(sky.commands.link(player, sky.text(player, "tour"), "visit", id)));
        actor.sendMessage(sky.text(actor, "sent"));
    }

    boolean invited(IslandData data, UUID target) {
        var inbox = invitations.getIfPresent(target);
        var invite = inbox == null ? null : inbox.get(data.id);
        return invite != null && invite.until > System.currentTimeMillis() && data.members.containsKey(invite.sender)
                && sky.flags.allowed(data, invite.sender, "invite");
    }

    List<UUID> inbox(UUID id) {
        var inbox = invitations.getIfPresent(id);
        if (inbox == null) return List.of();
        inbox.values().removeIf(i -> i.until < System.currentTimeMillis());
        return List.copyOf(inbox.keySet());
    }

    private void answer(Player player, String key, boolean accept) {
        UUID actor = player.getUniqueId();
        var options = inbox(actor);
        if (options.isEmpty()) throw new SkyProblem("errors.inbox");
        if (key.isBlank() && options.size() > 1) {
            sky.menus.open(player, "inbox");
            return;
        }
        UUID id = key.isBlank() ? options.getFirst() : UUID.fromString(key);
        var inbox = invitations.getIfPresent(actor);
        var invite = inbox == null ? null : inbox.get(id);
        if (invite == null || invite.until < System.currentTimeMillis()) throw new SkyProblem("errors.expired");
        if (!accept) {
            inbox.remove(id, invite);
            sky.presence.refresh(id);
            player.sendMessage(sky.text(player, "declined"));
            return;
        }
        join(player, id);
    }

    private void join(Player player, UUID id) {
        UUID actor = player.getUniqueId();
        sky.commands.done(player, sky.repo.players.run(actor, () -> sky.repo.edit(id, actor, Kind.TEAM, d -> {
            if (sky.member(actor) != null || d.bans.contains(actor) || !invited(d, actor)) {
                throw new SkyProblem("errors.join");
            }
            if (d.members.size() >= sky.cap(d.view(), "members", 4)) throw new SkyProblem("errors.full");
            d.coops.remove(actor);
            d.members.put(actor, new IslandData.Member("member", TriStateBitSet.EMPTY));
        })).thenAccept(data -> {
            invitations.invalidate(actor);
            sky.notifyPlayer(data.owner, "joined", player.getName());
        }));
    }

    private void visit(Player player, String key) {
        if (key.isBlank()) {
            sky.menus.open(player, "visit");
            return;
        }
        resolve(key).thenCompose(id -> {
            Island island = sky.island(id);
            if (island == null) island = sky.member(id);
            if (island == null) throw new SkyProblem("errors.island");
            return sky.repo.load(island.id());
        }).thenCompose(data -> sky.lifecycle.home(player, data, "", true)).whenComplete((ok, ex) -> {
            if (ex != null) sky.commands.failure(player, ex);
            else if (!ok) player.sendMessage(sky.text(player, "cancelled"));
        });
    }

    private void leave(Player player, String arg) {
        if (!sky.commands.confirm(player, "leave", arg, sky.text(player, "leave"))) return;
        var id = player.getUniqueId();
        Island island = sky.commands.island(player);
        sky.commands.done(player, sky.repo.edit(island.id(), id, Kind.TEAM, d -> {
            if (id.equals(d.owner)) throw new SkyProblem("errors.leave");
            d.members.remove(id);
        }).thenCompose(d -> sky.presence.evict(player, island.id())));
    }

    CompletableFuture<UUID> resolve(String name) {
        if (name.length() == 36) return CompletableFuture.completedFuture(UUID.fromString(name));
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return CompletableFuture.completedFuture(online.getUniqueId());
        return sky.players.byName(name).thenApply(id -> {
            if (id == null) throw new SkyProblem("errors.player", name);
            return id;
        });
    }

    private void target(Player p, String action, String arg) {
        String key = requiredFlag(action);
        var data = sky.commands.require(p, key);
        if (arg.isBlank()) {
            if (action.equals("coop")) sky.menus.open(p, "coop", java.util.Map.of("target", ""));
            else sky.menus.pick(p, action, data);
            return;
        }
        String[] parts = arg.split(" +");
        if (action.equals("role") && parts.length > 2) throw new SkyProblem("errors.invalid");
        if (action.equals("role") && parts.length == 1) {
            var resolved = resolve(parts[0]);
            UUID known = resolved.getNow(null);
            if (known != null) {
                sky.menus.roles(p, known, data);
                return;
            }
            resolved.thenCompose(target -> sky.plugin.scheduler().supplyOnEntity(p, () -> {
                sky.menus.roles(p, target, sky.commands.require(p, key));
                return (Void) null;
            })).exceptionally(ex -> sky.commands.failure(p, ex));
            return;
        }
        applyChange(p, action, arg, parts, key, data);
    }

    private static String requiredFlag(String action) {
        return switch (Action.valueOf(action.toUpperCase(java.util.Locale.ROOT))) {
            case TRANSFER, ROLE -> "role";
            case UNBAN -> "ban";
            case UNCOOP -> "coop";
            default -> action;
        };
    }

    private void applyChange(Player p, String action, String arg, String[] parts, String key, IslandData data) {
        if ((action.equals("transfer") || action.equals("kick")) &&
                !sky.commands.confirm(p, action + " " + parts[0], arg, sky.text(p, action))) return;
        UUID actor = p.getUniqueId();
        sky.commands.done(p, resolve(parts[0]).thenCompose(id -> {
            if (id.equals(actor)) throw new SkyProblem("errors.self");
            Kind kind = action.equals("transfer") ? Kind.TRANSFER : Kind.TEAM;
            return sky.repo.edit(data.id, actor, kind, d -> {
                if (!d.members.containsKey(actor) || !sky.flags.allowed(d, actor, key)) throw new SkyProblem("errors.access");
                change(action, parts, actor, id, d);
            }).thenCompose(d -> finishChange(action, id, d));
        }));
    }

    private CompletableFuture<Void> finishChange(String action, UUID target, IslandData d) {
        sky.notifyPlayer(target, "updated", d.name, action);
        Player player = Bukkit.getPlayer(target);
        if (action.equals("expel") || action.equals("kick") || action.equals("ban") || !d.mayEnter(target)) {
            var inbox = invitations.getIfPresent(target);
            if (inbox != null) inbox.remove(d.id);
            if (player != null) return sky.presence.evict(player, d.id);
            return sky.players.store.mutateAsync(target, "", data -> data.removed(d.id.toString(), action.equals("kick"))).thenApply(v -> null);
        }
        return CompletableFuture.completedFuture(null);
    }

    private static void change(String action, String[] args, UUID actor, UUID id, IslandData d) {
        Action operation = Action.valueOf(action.toUpperCase(java.util.Locale.ROOT));
        if (operation != Action.ROLE && operation != Action.COOP) RoleLadder.requireSuperior(d.priority(actor), d.priority(id), 0);
        switch (operation) {
            case KICK -> {
                if (d.members.remove(id) == null) throw new SkyProblem("errors.outsider");
            }
            case BAN -> {
                d.coops.remove(id);
                d.members.remove(id);
                d.bans.add(id);
            }
            case UNBAN -> d.bans.remove(id);
            case UNCOOP -> d.coops.remove(id);
            case COOP -> grant(args, actor, id, d);
            case EXPEL -> {
                if (d.members.containsKey(id)) throw new SkyProblem("errors.visitor");
            }
            case TRANSFER -> {
                if (!d.owner.equals(actor) || !d.members.containsKey(id)) throw new SkyProblem("errors.transfer");
                d.owner = id;
                d.members.put(id, new IslandData.Member("owner", TriStateBitSet.EMPTY));
                d.members.put(actor, new IslandData.Member("member", TriStateBitSet.EMPTY));
            }
            case ROLE -> assign(args[1], actor, id, d);
        }
    }

    private enum Action { KICK, BAN, UNBAN, UNCOOP, COOP, EXPEL, TRANSFER, ROLE }

    private static void assign(String role, UUID actor, UUID id, IslandData d) {
        var member = d.members.get(id);
        if (member == null || !d.roles.containsKey(role)) throw new SkyProblem("errors.role-member");
        RoleLadder.requireSuperior(d.priority(actor), d.priority(id), d.roles.get(role).priority());
        d.members.put(id, new IslandData.Member(role, member.bits()));
    }

    private static void grant(String[] args, UUID actor, UUID id, IslandData d) {
        if (d.members.containsKey(id) || d.bans.contains(id)) throw new SkyProblem("errors.coop");
        long ms = UnitParser.parseDuration(args.length > 1 ? args[1] : "30m").toMillis();
        if (ms < 1000 || ms > 30L * 86_400_000) throw new SkyProblem("errors.duration");
        String role = args.length > 3 ? args[3] : "coop";
        if (!d.roles.containsKey(role)) throw new SkyProblem("errors.role");
        RoleLadder.requireSuperior(d.priority(actor), d.priority(id), d.roles.get(role).priority());
        d.coops.put(id, new IslandData.Coop(System.currentTimeMillis() + ms, args.length > 2 && Boolean.parseBoolean(args[2]), role));
    }

    void expire() {
        long now = System.currentTimeMillis();
        for (Grant grant : sky.repo.expires.expiring(now, 60_000)) {
            Island island = sky.island(grant.island());
            if (island == null) continue;
            var owner = Bukkit.getPlayer(island.owner());
            if (owner == null) continue;
            var message = Component.text(sky.text(owner, "expiring", playerName(grant.player())))
                    .append(sky.commands.link(owner, sky.text(owner, "renew"), "coop", grant.player() + " 30m"));
            Player target = Bukkit.getPlayer(grant.player());
            if (target != null) message = message.append(sky.commands.link(owner, sky.text(owner, "permanent"), "invite", target.getName()));
            owner.sendMessage(message);
        }
        for (Grant grant : sky.repo.expires.due(now)) revoke(grant);
    }

    private void revoke(Grant grant) {
        if (sky.island(grant.island()) == null) return;
        sky.repo.edit(grant.island(), null, Kind.TEAM, data -> {
            var current = data.coops.get(grant.player());
            if (current != null && current.expires() == grant.expiresAt()) data.coops.remove(grant.player());
        }).whenComplete((data, error) -> {
            if (error != null) sky.plugin.scheduler().runAsyncDelayed(1000, () -> revoke(grant));
            else if (!data.coops.containsKey(grant.player())) {
                sky.notifyPlayer(grant.player(), "expired", data.name);
                sky.presence.refresh(data.id);
            }
        });
    }

    String playerName(UUID id) {
        var player = Bukkit.getPlayer(id);
        var cached = sky.players.store.getCached(id);
        return player != null ? player.getName() : cached != null ? cached.name() : id.toString();
    }

    private void chat(Player player, String text) {
        if (!sky.config.chat()) throw new SkyProblem("errors.chat");
        sky.commands.island(player);
        if (text.isBlank()) {
            if (!chatting.add(player.getUniqueId())) chatting.remove(player.getUniqueId());
            player.sendMessage(sky.text(player, "team-chat", sky.text(player, chatting.contains(player.getUniqueId()) ? "yes" : "no")));
        } else send(player, Component.text(text));
    }

    private void send(Player player, Component message) {
        var island = sky.member(player.getUniqueId());
        if (island == null) return;
        Set<UUID> recipients = new java.util.HashSet<>(sky.members(island.id()));
        for (UUID id : spying) {
            Player observer = Bukkit.getPlayer(id);
            if (observer != null && observer.hasPermission("aethersky.spy") && observer.hasPermission("aethersky.admin")) recipients.add(id);
        }
        for (UUID id : recipients) {
            Player receiver = Bukkit.getPlayer(id);
            if (receiver == null) continue;
            String label = sky.text(receiver, "team");
            receiver.sendMessage(Component.text(sky.text(receiver, "chat", label, island.name(), player.getName())).append(message));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void teamChat(AsyncChatEvent event) {
        if (!chatting.contains(event.getPlayer().getUniqueId())) return;
        event.setCancelled(true);
        send(event.getPlayer(), event.message());
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) {
        var id = event.getPlayer().getUniqueId();
        chatting.remove(id);
        spying.remove(id);
        if (sky.ready()) sky.repo.expires.logout(id).forEach(this::revoke);
    }
}
