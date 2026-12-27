package com.aether.sky.app;

import com.aether.core.math.UnitParser;
import com.aether.engine.session.AetherSession;
import com.aether.engine.session.SessionListener;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.domain.CoopExpirations.Grant;
import com.aether.sky.domain.RoleLadder;
import com.aether.sky.domain.TriStateBitSet;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

final class SkyTeams {
    private record Invitation(UUID sender, long until) {}
    private enum Action { KICK, BAN, UNBAN, UNCOOP, COOP, EXPEL, TRANSFER, ROLE }

    private final Cache<UUID, ConcurrentHashMap<UUID, Invitation>> invitations =
            Caffeine.newBuilder().maximumSize(10_000).expireAfterAccess(Duration.ofHours(1).plusSeconds(1)).build();
    private final SkyRuntime sky;
    private final SessionRegistry sessions;
    final SkyTeamChat chat;

    SkyTeams(SkyRuntime sky) {
        this.sky = sky;
        this.sessions = sky.plugin.get(SessionRegistry.class);
        chat = new SkyTeamChat(sky, sessions, () -> sky.config.chat());
    }

    void install(SkyCommands cmd) {
        var scope = sky.plugin.container().scope();
        sessions.addListener(new SessionListener() {
            @Override
            public void onQuit(AetherSession session) {
                if (sky.ready()) sky.repo.expires.logout(session.playerId()).forEach(g -> revoke(g, 0));
            }
        }, scope);
        chat.install(cmd, scope);
        cmd.player("invite", this::invite, p -> onlineNames(p));
        cmd.player("accept", (p, arg) -> answer(p, arg, true));
        cmd.player("deny", (p, arg) -> answer(p, arg, false));
        cmd.player("visit", this::visit, p -> onlineNames(p));
        cmd.player("leave", this::leave);
        for (String action : List.of("kick", "ban", "unban", "coop", "uncoop", "expel", "transfer", "role")) {
            cmd.player(action, (p, arg) -> target(p, action, arg), p -> onlineNames(p));
        }
    }

    private List<String> onlineNames(Player viewer) {
        var visible = sky.plugin.get(PlayerVisibilityService.class);
        return sky.presence.players().stream()
                .filter(p -> !p.equals(viewer) && visible.canSee(viewer, p))
                .map(Player::getName).toList();
    }

    void invite(Player actor, String name) {
        if (name.isBlank()) {
            sky.menus.open(actor, "invite");
            return;
        }
        Player player = Bukkit.getPlayerExact(name);
        if (player == null || !sky.plugin.get(PlayerVisibilityService.class).canSee(actor, player)) throw new SkyProblem("errors.online");
        UUID target = player.getUniqueId(), sender = actor.getUniqueId();
        IslandData d = sky.access.require(actor, "invite");
        if (sky.member(target) != null || d.bans.contains(target)) throw new SkyProblem("errors.invite-blocked");
        long ttlMs = sky.config.limits().inviteSeconds() * 1000L;
        var invitation = new Invitation(sender, System.currentTimeMillis() + ttlMs);
        invitations.get(target, ignored -> new ConcurrentHashMap<>()).put(d.id, invitation);
        UUID island = d.id;
        sky.plugin.scheduler().runAsyncDelayed(ttlMs + 500, () -> {
            var inbox = invitations.getIfPresent(target);
            if (!sky.ready() || (inbox != null && !inbox.remove(island, invitation))) return;
            if (island.equals(sky.repo.directory.position(target))) sky.presence.refreshPlayer(target);
        });
        String id = d.id.toString();
        player.sendMessage(sky.message("invite", actor.getName(), d.name)
                .append(sky.commands.link(player, sky.message("accept"), "accept", id))
                .append(sky.commands.link(player, sky.message("deny"), "deny", id))
                .append(sky.commands.link(player, sky.message("tour"), "visit", id)));
        actor.sendMessage(sky.message("sent"));
    }

    void clearInvitationsForIsland(UUID islandId) {
        for (var inbox : invitations.asMap().values()) inbox.remove(islandId);
    }

    boolean invited(IslandData data, UUID target) {
        var inbox = invitations.getIfPresent(target);
        var invite = inbox == null ? null : inbox.get(data.id);
        return invite != null && invite.until > System.currentTimeMillis()
                && data.members.containsKey(invite.sender) && sky.flags.allowedIsland(data, invite.sender, "invite");
    }

    List<UUID> inbox(UUID id) {
        var inbox = invitations.getIfPresent(id);
        if (inbox == null) return List.of();
        long now = System.currentTimeMillis();
        return inbox.entrySet().stream().filter(entry -> entry.getValue().until > now)
                .map(java.util.Map.Entry::getKey).toList();
    }

    private void answer(Player player, String key, boolean accept) {
        UUID actor = player.getUniqueId();
        var options = inbox(actor);
        if (options.isEmpty()) throw new SkyProblem("errors.inbox");
        if (key.isBlank() && options.size() > 1) {
            sky.menus.open(player, "inbox");
            return;
        }
        UUID id;
        try {
            id = key.isBlank() ? options.getFirst() : UUID.fromString(key);
        } catch (IllegalArgumentException ex) {
            throw new SkyProblem("errors.invalid");
        }
        var inbox = invitations.getIfPresent(actor);
        var invite = inbox == null ? null : inbox.get(id);
        if (invite == null || invite.until < System.currentTimeMillis()) throw new SkyProblem("errors.expired");
        if (!accept) {
            inbox.remove(id, invite);
            if (id.equals(sky.repo.directory.position(actor))) sky.presence.refreshPlayer(actor);
            player.sendMessage(sky.message("declined"));
            return;
        }
        join(player, id);
    }

    private void join(Player player, UUID id) {
        UUID actor = player.getUniqueId();
        sky.commands.done(player, sky.repo.players.run(actor, () ->
                sky.db().readAsync(s -> sky.repo.store.hasLockedMembership(s, actor)).thenCompose(locked -> {
                    if (locked) throw new SkyProblem("errors.already");
                    return sky.repo.edit(id, actor, Kind.TEAM, d -> {
                        if (sky.member(actor) != null || d.bans.contains(actor) || !invited(d, actor)) throw new SkyProblem("errors.join");
                        if (d.members.size() >= sky.cap(d.view(), "members", sky.config.limits().defaultMembers())) throw new SkyProblem("errors.full");
                        d.coops.remove(actor);
                        d.members.put(actor, new IslandData.Member("member", TriStateBitSet.EMPTY));
                    });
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
            else if (!ok) player.sendMessage(sky.message("cancelled"));
        });
    }

    private void leave(Player player, String arg) {
        UUID id = player.getUniqueId();
        IslandData data = sky.access.require(player, "");
        if (id.equals(data.owner)) throw new SkyProblem("errors.leave");
        sky.commands.confirm(player, sky.text(player, "leave"), Component.text(data.name), () ->
                sky.commands.done(player, sky.repo.edit(data.id, id, Kind.TEAM, d -> {
                    if (id.equals(d.owner)) throw new SkyProblem("errors.leave");
                    d.removeMember(id);
                }).thenCompose(d -> sky.presence.evict(player, data.id, false))));
    }

    CompletableFuture<UUID> resolve(String name) {
        if (SkyAdminCommands.UUID_TEXT.matcher(name).matches()) {
            return CompletableFuture.completedFuture(UUID.fromString(name));
        }
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return CompletableFuture.completedFuture(online.getUniqueId());
        return sky.storage().players().byName(name).thenApply(id -> {
            if (id == null) throw new SkyProblem("errors.player", name);
            return id;
        });
    }

    private void target(Player p, String action, String arg) {
        String key = requiredFlag(action);
        var data = sky.access.require(p, key);
        if (arg.isBlank()) {
            if ("coop".equals(action)) sky.menus.open(p, "coop", Map.of("target", ""));
            else sky.menus.pick(p, action, data);
            return;
        }
        String[] parts = arg.split(" +");
        if ("role".equals(action) && parts.length > 2) throw new SkyProblem("errors.invalid");
        if ("role".equals(action) && parts.length == 1) {
            sky.menus.nav.openAfter(p, sky.plugin.scheduler(), resolve(parts[0]),
                target -> sky.menus.roles(p, target, sky.access.require(p, key)))
                .exceptionally(ex -> sky.commands.failure(p, ex));
            return;
        }
        applyChange(p, action, parts, key, data);
    }

    private static String requiredFlag(String action) {
        return switch (Action.valueOf(action.toUpperCase(Locale.ROOT))) {
            case TRANSFER, ROLE -> "role";
            case UNBAN -> "ban";
            case UNCOOP -> "coop";
            default -> action;
        };
    }

    private void applyChange(Player p, String action, String[] parts, String key, IslandData data) {
        UUID actor = p.getUniqueId();
        resolve(parts[0]).thenCompose(id -> {
            if (!sky.presence.current(p)) throw new SkyProblem("errors.stale");
            if (id.equals(actor)) throw new SkyProblem("errors.self");
            if ("expel".equals(action)) {
                expelOnly(p, actor, id, data);
                return CompletableFuture.<Void>completedFuture(null);
            }
            validatePreview(action, actor, id, data);
            Runnable commit = () -> executeChange(p, action, parts, key, actor, id, data.id);
            if ("transfer".equals(action) || "kick".equals(action) || "ban".equals(action)) {
                return sky.plugin.scheduler().<Void>supplyOnEntity(p, () -> {
                    sky.commands.confirm(p, sky.text(p, "actions." + action), Component.text(playerName(id)), commit);
                    return null;
                });
            }
            commit.run();
            return CompletableFuture.<Void>completedFuture(null);
        }).exceptionally(ex -> sky.commands.failure(p, ex));
    }

    private void expelOnly(Player p, UUID actor, UUID id, IslandData data) {
        if (data.members.containsKey(id)) throw new SkyProblem("errors.visitor");
        if (!data.id.equals(sky.repo.directory.position(id))) throw new SkyProblem("errors.visitor");
        PermissionActions.checkLadder(RoleLadder.checkSuperior(data.priority(actor), data.priority(id)));
        Player target = Bukkit.getPlayer(id);
        if (target == null) throw new SkyProblem("errors.online");
        sky.commands.done(p, sky.presence.evict(target, data.id, true));
    }

    private static void validatePreview(String action, UUID actor, UUID id, IslandData d) {
        Action op = Action.valueOf(action.toUpperCase(Locale.ROOT));
        if (op == Action.KICK && !d.members.containsKey(id)) throw new SkyProblem("errors.outsider");
        if (op == Action.TRANSFER && (!d.owner.equals(actor) || !d.members.containsKey(id))) throw new SkyProblem("errors.transfer");
        if (op != Action.ROLE && op != Action.COOP) {
            PermissionActions.checkLadder(RoleLadder.checkSuperior(d.priority(actor), d.priority(id)));
        }
    }

    private void executeChange(Player p, String action, String[] parts, String key, UUID actor, UUID id, UUID islandId) {
        Kind kind = "transfer".equals(action) ? Kind.TRANSFER : Kind.TEAM;
        var wasMember = new java.util.concurrent.atomic.AtomicBoolean();
        sky.commands.done(p, sky.repo.edit(islandId, actor, kind, d -> {
            if (!d.members.containsKey(actor) || !sky.flags.allowedIsland(d, actor, key)) throw new SkyProblem("errors.access");
            wasMember.set(d.members.containsKey(id));
            change(action, parts, actor, id, d, sky.config.limits().maxCoopDays());
        }).thenCompose(d -> finishChange(action, id, d, wasMember.get())));
    }

    private CompletableFuture<Void> finishChange(String action, UUID target, IslandData d, boolean wasMember) {
        sky.notifyPlayer(target, "updated", d.name, sky.message("actions." + action.replace(':', '-')));
        if (!"kick".equals(action) && !"ban".equals(action)) return CompletableFuture.completedFuture(null);
        var inbox = invitations.getIfPresent(target);
        if (inbox != null) inbox.remove(d.id);
        Player player = Bukkit.getPlayer(target);
        if (player != null) return sky.presence.evict(player, d.id, false);
        String fallback = sky.storage().players().cachedName(target);
        return sky.storage().players().store.mutateAsync(target, fallback == null ? "" : fallback,
                        data -> data.removed(d.id.toString(), wasMember))
                .thenApply(v -> null);
    }

    private static void change(String action, String[] args, UUID actor, UUID id, IslandData d, int maxCoopDays) {
        Action operation = Action.valueOf(action.toUpperCase(Locale.ROOT));
        if (operation != Action.ROLE && operation != Action.COOP) {
            PermissionActions.checkLadder(RoleLadder.checkSuperior(d.priority(actor), d.priority(id)));
        }
        switch (operation) {
            case KICK -> { if (!d.removeMember(id)) throw new SkyProblem("errors.outsider"); }
            case BAN -> {
                d.coops.remove(id);
                d.removeMember(id);
                d.bans.add(id);
            }
            case UNBAN -> d.bans.remove(id);
            case UNCOOP -> d.coops.remove(id);
            case COOP -> grant(args, actor, id, d, maxCoopDays);
            case EXPEL -> throw new IllegalStateException("EXPEL does not mutate IslandData");
            case TRANSFER -> {
                if (!d.owner.equals(actor) || !d.members.containsKey(id)) throw new SkyProblem("errors.transfer");
                d.transferOwner(actor, id);
            }
            case ROLE -> assign(args[1], actor, id, d);
        }
    }

    private static void assign(String role, UUID actor, UUID id, IslandData d) {
        var member = d.members.get(id);
        if (member == null || !d.roles.containsKey(role)) throw new SkyProblem("errors.role-member");
        PermissionActions.checkLadder(RoleLadder.checkSuperior(d.priority(actor), d.priority(id), d.roles.get(role).priority()));
        d.members.put(id, new IslandData.Member(role, member.bits()));
    }

    private static void grant(String[] args, UUID actor, UUID id, IslandData d, int maxCoopDays) {
        if (d.members.containsKey(id) || d.bans.contains(id)) throw new SkyProblem("errors.coop");
        long ms = UnitParser.parseDuration(args.length > 1 ? args[1] : "30m").toMillis();
        if (ms < 1000L || ms > maxCoopDays * 86_400_000L) throw new SkyProblem("errors.duration");
        String role = args.length > 3 ? args[3] : "coop";
        if (!d.roles.containsKey(role)) throw new SkyProblem("errors.role");
        PermissionActions.checkLadder(RoleLadder.checkSuperior(d.priority(actor), d.priority(id), d.roles.get(role).priority()));
        d.coops.put(id, new IslandData.Coop(System.currentTimeMillis() + ms, args.length > 2 && Boolean.parseBoolean(args[2]), role));
    }

    void expire() {
        long now = System.currentTimeMillis();
        for (Grant grant : sky.repo.expires.expiring(now, 60_000)) {
            Island island = sky.island(grant.island());
            if (island == null) continue;
            Player owner = Bukkit.getPlayer(island.owner());
            IslandData data = sky.repo.cached(island.id());
            if (owner == null || data == null) continue;
            IslandData.Coop current = data.coops.get(grant.player());
            String renewArgs = grant.player() + " 30m " + (current != null && current.logout()) + " "
                    + (current == null ? "coop" : current.role());
            Component message = sky.message("expiring", playerName(grant.player()))
                    .append(sky.commands.link(owner, sky.message("renew"), "coop", renewArgs));
            Player target = Bukkit.getPlayer(grant.player());
            if (target != null) message = message.append(sky.commands.link(owner, sky.message("permanent"), "invite", target.getName()));
            owner.sendMessage(message);
        }
        for (Grant grant : sky.repo.expires.due(now)) revoke(grant, 0);
    }

    private void revoke(Grant grant, int attempt) {
        if (sky.island(grant.island()) == null) return;
        sky.repo.locked(grant.island(), () -> sky.repo.load(grant.island()).thenCompose(data -> {
            var current = data.coops.get(grant.player());
            if (current == null || current.expires() != grant.expiresAt()) {
                return CompletableFuture.completedFuture(false);
            }
            IslandData next = data.copy();
            next.coops.remove(grant.player());
            return sky.repo.save(data, next, null, Kind.TEAM).thenApply(saved -> {
                sky.notifyPlayer(grant.player(), "expired", saved.name);
                return true;
            });
        })).whenComplete((removed, error) -> {
            if (error == null) return;
            if (attempt >= 5) {
                sky.plugin.getSLF4JLogger().error("Failed to revoke expired coop {} after {} retries", grant, attempt, error);
                return;
            }
            sky.plugin.scheduler().runAsyncDelayed(1000L << Math.min(attempt, 4), () -> revoke(grant, attempt + 1));
        });
    }

    String playerName(UUID id) {
        Player player = Bukkit.getPlayer(id);
        if (player != null) return player.getName();
        String cached = sky.storage().players().cachedName(id);
        return cached != null ? cached : id.toString().substring(0, 8);
    }
}
