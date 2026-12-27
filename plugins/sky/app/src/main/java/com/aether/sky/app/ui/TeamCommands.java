package com.aether.sky.app.ui;

import com.aether.core.math.UnitParser;
import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.PermissionScope;
import com.aether.sky.app.runtime.SkyRuntime;
import com.aether.sky.domain.TemplateHierarchy;
import com.aether.sky.domain.TriStateBitSet;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class TeamCommands {
    private enum Action { KICK, BAN, UNBAN, UNCOOP, COOP, EXPEL, TRANSFER, ASSIGN }

    private final SkyUi ui;
    private final SkyRuntime sky;
    private final SessionRegistry sessions;
    private final PlayerVisibilityService visibility;
    final TeamChatListener chat;

    TeamCommands(SkyUi ui) {
        this.ui = ui;
        sky = ui.runtime;
        this.sessions = sky.plugin.get(SessionRegistry.class);
        visibility = sky.plugin.get(PlayerVisibilityService.class);
        chat = new TeamChatListener(sky, sessions, () -> sky.config().chat());
    }

    void install(SkyCommandRouter cmd) {
        var scope = sky.plugin.container().scope();
        chat.install(cmd, scope);
        cmd.player("clearvisitors", (p, arg) -> {
            int evicted = clearVisitors(sky.access.require(p, "expel"));
            p.sendMessage(sky.message("access.cleared-visitors", evicted));
        });
        cmd.player("inbox", (p, arg) -> ui.menus.open(p, "inbox"));
        cmd.player("search", (p, arg) -> ui.menus.open(p, "invite", Map.of("filter", arg)));
        cmd.player("coopselect", (p, arg) -> ui.menus.open(p, "invite", Map.of("branch", "coopselect", "filter", arg)));
        cmd.player("members", (p, arg) -> ui.menus.people(p, arg));
        cmd.player("invite", this::invite, this::onlineNames);
        cmd.player("accept", (p, arg) -> answer(p, arg, true));
        cmd.player("deny", (p, arg) -> answer(p, arg, false));
        cmd.player("visit", this::visit, this::onlineNames);
        cmd.player("leave", this::leave);
        for (String action : List.of("kick", "ban", "unban", "coop", "uncoop", "expel", "transfer", "assign")) {
            cmd.player(action, (p, arg) -> target(p, action, arg), this::onlineNames);
        }
    }

    private int clearVisitors(IslandData d) {
        int count = 0;
        for (UUID id : sky.repository().directory.onlinePlayersOnIsland(d.id())) {
            if (d.members().containsKey(id) || d.coop(id)) continue;
            Player player = sessions.onlinePlayer(id);
            if (player != null && !sky.presence.bypass(player)) {
                sky.presence.evict(player, d.id(), true).exceptionally(sky::log);
                count++;
            }
        }
        return count;
    }

    private List<String> onlineNames(Player viewer) {
        return visibility.visiblePlayers(viewer).filter(p -> !p.equals(viewer))
                .map(Player::getName).toList();
    }

    void invite(Player actor, String name) {
        if (name.isBlank()) {
            ui.menus.open(actor, "invite");
            return;
        }
        Player player = Bukkit.getPlayerExact(name);
        if (player == null || !visibility.canSee(actor, player)) throw new SkyProblem("errors.online");
        UUID target = player.getUniqueId(), sender = actor.getUniqueId();
        IslandData d = sky.access.require(actor, "invite");
        if (sky.member(target) != null || d.bans().contains(target)) throw new SkyProblem("errors.invite-blocked");
        sky.invitations.send(target, sender, d.id(), sky.config().limits().inviteSeconds() * 1000L);
        String id = d.id().toString();
        player.sendMessage(sky.message("invite", actor.getName(), d.name())
                .append(sky.feedback.link(sky.message("accept"), "accept", id))
                .append(sky.feedback.link(sky.message("deny"), "deny", id))
                .append(sky.feedback.link(sky.message("tour"), "visit", id)));
        actor.sendMessage(sky.message("sent"));
    }

    private void answer(Player player, String key, boolean accept) {
        UUID actor = player.getUniqueId();
        var options = sky.invitations.inbox(actor);
        if (options.isEmpty()) throw new SkyProblem("errors.inbox");
        if (key.isBlank() && options.size() > 1) {
            ui.menus.open(player, "inbox");
            return;
        }
        UUID id;
        try {
            id = key.isBlank() ? options.getFirst() : UUID.fromString(key);
        } catch (IllegalArgumentException ex) {
            throw new SkyProblem("errors.invalid");
        }
        if (!accept) {
            sky.invitations.decline(id, actor);
            player.sendMessage(sky.message("declined"));
            return;
        }
        if (!sky.invitations.hasInvitation(id, actor)) throw new SkyProblem("errors.expired");
        join(player, id);
    }

    private void join(Player player, UUID id) {
        UUID actor = player.getUniqueId();
        ui.commands.done(player, sky.repository().withPlayerLock(actor, () ->
                sky.db().readAsync(s -> sky.repository().store.hasLockedMembership(s, actor)).thenCompose(locked -> {
                    if (locked) throw new SkyProblem("errors.already");
                    return sky.repository().edit(id, actor, Kind.TEAM, d -> {
                        if (sky.member(actor) != null || d.bans().contains(actor) || !sky.invitations.invited(d, actor)) throw new SkyProblem("errors.join");
                        if (d.members().size() >= sky.cap(d.view(), "members", sky.config().limits().defaultMembers())) throw new SkyProblem("errors.full");
                        d.coops().remove(actor);
                        d.members().put(actor, new IslandData.Member("member", TriStateBitSet.EMPTY));
                    });
                })).thenAccept(data -> {
            sky.invitations.clearInbox(actor);
            sky.notifyPlayer(data.owner(), "joined", player.getName());
        }));
    }

    private void visit(Player player, String key) {
        if (key.isBlank()) {
            ui.menus.open(player, "visit");
            return;
        }
        sky.resolvePlayerId(key).thenCompose(id -> {
            Island island = sky.island(id);
            if (island == null) island = sky.member(id);
            if (island == null) throw new SkyProblem("errors.island");
            return sky.repository().load(island.id());
        }).thenCompose(data -> sky.travel.home(player, data, "", true)).whenComplete((ok, ex) -> {
            if (ex != null) sky.feedback.failure(player, ex);
            else if (!ok) player.sendMessage(sky.message("cancelled"));
        });
    }

    private void leave(Player player, String arg) {
        UUID id = player.getUniqueId();
        IslandData data = sky.access.require(player, "");
        if (id.equals(data.owner())) throw new SkyProblem("errors.leave");
        ui.commands.confirm(player, sky.text(player, "leave"), Component.text(data.name()), viewer ->
                ui.commands.done(viewer, sky.repository().edit(data.id(), id, Kind.TEAM, d -> {
                    if (id.equals(d.owner())) throw new SkyProblem("errors.leave");
                    d.removeMember(id);
                }).thenCompose(d -> sky.presence.evict(viewer, data.id(), false))));
    }

    private void target(Player p, String action, String arg) {
        String key = requiredFlag(action);
        var data = sky.access.require(p, key);
        if (arg.isBlank()) {
            if ("coop".equals(action)) ui.menus.open(p, "coop", Map.of("target", ""));
            else ui.menus.pick(p, action, data);
            return;
        }
        String[] parts = arg.split(" +");
        if ("assign".equals(action) && parts.length > 2) throw new SkyProblem("errors.invalid");
        if ("assign".equals(action) && parts.length == 1) {
            ui.menus.nav.openAfter(p, sky.plugin.scheduler(), sky.resolvePlayerId(parts[0]),
                target -> ui.menus.templates(p, target, sky.access.require(p, key)))
                .exceptionally(ex -> sky.feedback.failure(p, ex));
            return;
        }
        applyChange(p, action, parts, key, data);
    }

    private static String requiredFlag(String action) {
        return switch (Action.valueOf(action.toUpperCase(Locale.ROOT))) {
            case TRANSFER, ASSIGN -> "assign";
            case UNBAN -> "ban";
            case UNCOOP -> "coop";
            default -> action;
        };
    }

    private void applyChange(Player p, String action, String[] parts, String key, IslandData data) {
        UUID actor = p.getUniqueId();
        sky.resolvePlayerId(parts[0]).thenCompose(id -> {
            if (!sky.presence.current(p)) throw new SkyProblem("errors.stale");
            if (id.equals(actor)) throw new SkyProblem("errors.self");
            if ("expel".equals(action)) {
                ui.commands.done(p, sky.access.withAccess(data.view(), null, null, actor, key,
                        latest -> expelOnly(actor, id, latest)));
                return CompletableFuture.<Void>completedFuture(null);
            }
            validatePreview(action, actor, id, data);
            java.util.function.Consumer<Player> commit = viewer -> executeChange(viewer, action, parts, key, actor, id, data.id());
            if ("transfer".equals(action) || "kick".equals(action) || "ban".equals(action)) {
                return sky.plugin.scheduler().<Void>supplyOnEntity(p, () -> {
                    ui.commands.confirm(p, sky.text(p, "actions." + action), Component.text(sky.feedback.displayName(id)), commit);
                    return null;
                });
            }
            commit.accept(p);
            return CompletableFuture.<Void>completedFuture(null);
        }).exceptionally(ex -> sky.feedback.failure(p, ex));
    }

    private CompletableFuture<Void> expelOnly(UUID actor, UUID id, IslandData data) {
        if (data.members().containsKey(id)) throw new SkyProblem("errors.visitor");
        if (!data.id().equals(sky.repository().directory.position(id))) throw new SkyProblem("errors.visitor");
        PermissionCommands.checkLadder(TemplateHierarchy.checkSuperior(data.priority(actor), data.priority(id)));
        Player target = sessions.onlinePlayer(id);
        if (target == null) throw new SkyProblem("errors.online");
        return sky.presence.evict(target, data.id(), true);
    }

    private static void validatePreview(String action, UUID actor, UUID id, IslandData d) {
        Action op = Action.valueOf(action.toUpperCase(Locale.ROOT));
        if (op == Action.KICK && !d.members().containsKey(id)) throw new SkyProblem("errors.outsider");
        if (op == Action.TRANSFER && (!d.owner().equals(actor) || !d.members().containsKey(id))) throw new SkyProblem("errors.transfer");
        if (op != Action.ASSIGN && op != Action.COOP) {
            PermissionCommands.checkLadder(TemplateHierarchy.checkSuperior(d.priority(actor), d.priority(id)));
        }
    }

    private void executeChange(Player p, String action, String[] parts, String key, UUID actor, UUID id, UUID islandId) {
        Kind kind = "transfer".equals(action) ? Kind.TRANSFER : Kind.TEAM;
        var wasMember = new java.util.concurrent.atomic.AtomicBoolean();
        ui.commands.done(p, sky.repository().edit(islandId, actor, kind, d -> {
            if (!d.members().containsKey(actor) || !sky.flags.allowedIsland(d, actor, key)) throw new SkyProblem("errors.access");
            wasMember.set(d.members().containsKey(id));
            change(action, parts, actor, id, d, sky.config().limits().maxCoopDays());
        }).thenCompose(d -> finishChange(action, id, d, wasMember.get())));
    }

    private CompletableFuture<Void> finishChange(String action, UUID target, IslandData d, boolean wasMember) {
        sky.notifyPlayer(target, "updated", d.name(), sky.message("actions." + action.replace(':', '-')));
        if (!"kick".equals(action) && !"ban".equals(action)) return CompletableFuture.completedFuture(null);
        sky.invitations.revoke(d.id(), target);
        Player player = sessions.onlinePlayer(target);
        if (player != null) return sky.presence.evict(player, d.id(), false);
        String fallback = sky.storage().players().cachedName(target);
        return sky.storage().players().store.mutateAsync(target, fallback == null ? "" : fallback,
                        data -> data.removed(d.id().toString(), wasMember))
                .thenApply(v -> null);
    }

    private static void change(String action, String[] args, UUID actor, UUID id, IslandData d, int maxCoopDays) {
        Action operation = Action.valueOf(action.toUpperCase(Locale.ROOT));
        if (operation != Action.ASSIGN && operation != Action.COOP) {
            PermissionCommands.checkLadder(TemplateHierarchy.checkSuperior(d.priority(actor), d.priority(id)));
        }
        switch (operation) {
            case KICK -> { if (!d.removeMember(id)) throw new SkyProblem("errors.outsider"); }
            case BAN -> {
                d.coops().remove(id);
                d.removeMember(id);
                d.bans().add(id);
            }
            case UNBAN -> d.bans().remove(id);
            case UNCOOP -> d.coops().remove(id);
            case COOP -> grant(args, actor, id, d, maxCoopDays);
            case EXPEL -> throw new IllegalStateException("EXPEL does not mutate IslandData");
            case TRANSFER -> {
                if (!d.owner().equals(actor) || !d.members().containsKey(id)) throw new SkyProblem("errors.transfer");
                d.transferOwner(actor, id);
            }
            case ASSIGN -> assign(args[1], actor, id, d);
        }
    }

    private static void assign(String template, UUID actor, UUID id, IslandData d) {
        var member = d.members().get(id);
        if (member == null || !d.templates().containsKey(template)) throw new SkyProblem("errors.template-member");
        PermissionCommands.checkLadder(TemplateHierarchy.checkSuperior(d.priority(actor), d.priority(id), d.templates().get(template).priority()));
        d.members().put(id, new IslandData.Member(template, member.bits()));
    }

    private static void grant(String[] args, UUID actor, UUID id, IslandData d, int maxCoopDays) {
        if (d.members().containsKey(id) || d.bans().contains(id)) throw new SkyProblem("errors.coop");
        long ms = UnitParser.parseDuration(args.length > 1 ? args[1] : "30m").toMillis();
        if (ms < 1000L || ms > maxCoopDays * 86_400_000L) throw new SkyProblem("errors.duration");
        String template = args.length > 3 ? args[3] : "coop";
        if (!d.templates().containsKey(template)) throw new SkyProblem("errors.template");
        PermissionCommands.checkLadder(TemplateHierarchy.checkSuperior(d.priority(actor), d.priority(id), d.templates().get(template).priority()));
        d.coops().put(id, new IslandData.Coop(System.currentTimeMillis() + ms, args.length > 2 && Boolean.parseBoolean(args[2]), template));
    }

    String subject(Player viewer, PermissionScope scope) {
        if (scope.member() != null) return sky.feedback.displayName(scope.member());
        return sky.labels.templateName(viewer, scope.kind() == com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope.TEMPLATE
                ? scope.worldLayers().name() : scope.target());
    }
}
