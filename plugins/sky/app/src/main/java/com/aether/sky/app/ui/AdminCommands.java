package com.aether.sky.app.ui;

import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.core.kernel.ReloadReport;
import com.aether.gameplay.player.PlayerVisibilityService;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.app.permission.IslandPolicy;
import com.aether.sky.app.permission.PermissionScope;
import com.aether.sky.app.player.SkyPlayers;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.runtime.SkyRuntime;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

final class AdminCommands {
    static final Set<String> WORKS_BEFORE_READY = Set.of("reload", "backup", "restore", "reloadblueprints", "doctor", "dump", "help", "db", "info");
    final SkyUi ui;
    final SkyRuntime sky;
    private final PlayerVisibilityService visibility;

    AdminCommands(SkyUi ui) {
        this.ui = ui;
        sky = ui.runtime;
        visibility = sky.plugin.get(PlayerVisibilityService.class);
    }

    void install(SkyCommandRouter cmd) {
        new AdminIslands(this).install(cmd);
        new AdminAccess(this).install(cmd);
        new AdminSystem(this).install(cmd);
        cmd.admin("blueprints", (sender, args) -> sky.blueprintEditor.command(requirePlayer(sender), args),
                sender -> List.of("schem pos1", "schem pos2", "schem origin", "schem show", "schem clearcache",
                        "schem list", "schem export", "schem import", "schem save", "schem paste", "schem delete", "schem rename"));
        cmd.admin("reload", (sender, arg) -> reload(sender));
        cmd.admin("setspawn", (sender, arg) -> reply(sender, sky.spawn.set(requirePlayer(sender), sky.storage().tables()),
                ignored -> sky.message("admin-spawn")));
        cmd.admin("wand", (sender, arg) -> sky.blueprintEditor.wand(requirePlayer(sender)));
        cmd.admin("saveblueprint", (sender, arg) -> sky.blueprintEditor.save(requirePlayer(sender), arg));
        cmd.admin("import", (sender, arg) -> sky.blueprintEditor.importFile(requirePlayer(sender), arg));
        cmd.admin("reloadblueprints", this::reloadBlueprints);
        cmd.admin("backup", this::backup, sender -> List.of("list"));
        cmd.admin("restore", this::restore, sender -> !sky.storageReady() ? List.of() : sky.storage().archive().suggestions());
        cmd.admin("listdeleted", this::listDeleted);
        cmd.admin("quarantined", this::listQuarantined);
        cmd.admin("recover", this::recover);
        cmd.admin("undelete", this::undelete);
        cmd.admin("audit", this::audit, visibility::visibleNames);
        cmd.admin("info", this::info, visibility::visibleNames);
        cmd.admin("tp", this::tp, visibility::visibleNames);
        cmd.admin("size", this::size, visibility::visibleNames);
        cmd.admin("bypass", (sender, arg) -> sender.sendMessage(sky.message("admin-bypass", sky.presence.toggle(requirePlayer(sender), false))));
        cmd.admin("why", this::why, this::whySuggestions);
    }

    private List<String> whySuggestions(CommandSender sender) {
        List<String> out = new ArrayList<>();
        visibility.visiblePlayers(sender).forEach(player -> out.add(player.getName()));
        for (var flag : sky.flags.orderedFlags()) {
            if (!"environment".equals(flag.key())) out.add(flag.key());
        }
        return out;
    }

    Component status(CommandSender sender) {
        Player p = sender instanceof Player player ? player : null;
        Throwable err = sky.startupError();
        Component state = sky.ready() ? sky.message("ready")
                : err != null ? sky.message("error", err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage())
                : sky.message("standby");
        if (sky.ready()) state = sky.message("admin-overview", state, sky.repository().store.profile.id(), sky.worlds().size(),
                sky.islands().size(), sky.occupiedIslands().size());
        return sky.message("status", state,
                String.join(sky.text(p, "divider"), ui.commands.adminCommands().stream().sorted().toList()));
    }

    static @org.jspecify.annotations.Nullable UUID actor(CommandSender sender) {
        return sender instanceof Player p ? p.getUniqueId() : null;
    }

    void target(CommandSender sender, String target, java.util.function.Consumer<Island> action) {
        target(sender, resolveTarget(sender, target), action);
    }

    void target(CommandSender sender, CompletableFuture<Island> target, java.util.function.Consumer<Island> action) {
        var thread = sky.plugin.scheduler().senderThread(sender);
        target.thenAcceptAsync(island -> {
            if (!sender.hasPermission("aethersky.admin")) throw new SkyProblem("errors.command");
            action.accept(island);
        }, thread).exceptionally(ex -> sky.feedback.failure(sender, ex));
    }

    void confirm(CommandSender sender, Island island, String action, java.util.function.Consumer<CommandSender> execute) {
        ui.commands.confirmAdmin(sender, ui.commands.adminCommand(action.split(" ", 2)[0]),
                sky.message("admin-confirm", island.displayName(), island.id(), action), execute);
    }

    CompletableFuture<IslandData> edit(CommandSender sender, Island island, Kind kind,
                                       java.util.function.Consumer<IslandData> operation) {
        return sky.repository().edit(island.id(), actor(sender), kind, data -> {
            if (!island.equals(data.view())) throw new SkyProblem("errors.stale");
            operation.accept(data);
        });
    }

    static Player requirePlayer(CommandSender sender) {
        if (sender instanceof Player p) return p;
        throw new SkyProblem("player-only");
    }

    <T> void reply(CommandSender sender, CompletableFuture<T> work, Function<T, Component> message) {
        work.thenApply(message)
                .exceptionally(error -> sky.feedback.errorMessage(sender, error))
                .thenAccept(sky.plugin.scheduler().replyTo(sender));
    }

    private void reload(CommandSender sender) {
        reply(sender, sky.plugin.reloadComponentsAsync(), report -> switch (report) {
            case ReloadReport.Success ok -> sky.message("admin-reloaded", ok.reloadedCount(), ok.elapsedNanos() / 1_000_000L)
                    .colorIfAbsent(NamedTextColor.GREEN);
            case ReloadReport.Failure fail -> sky.message("admin-reload-failed", fail.phase(), String.join("; ", fail.errors()))
                    .colorIfAbsent(NamedTextColor.RED);
        });
    }

    private void reloadBlueprints(CommandSender sender, String arg) {
        sky.blueprints.load().handle((v, ex) -> {
            if (ex != null) {
                sky.log(ex);
                return sky.message("admin-blueprints-failed", String.valueOf(ex.getMessage())).colorIfAbsent(NamedTextColor.RED);
            }
            return sky.message("admin-blueprints-reloaded", sky.blueprints.options().size()).colorIfAbsent(NamedTextColor.GREEN);
        }).thenAccept(sky.plugin.scheduler().replyTo(sender));
    }

    private void backup(CommandSender sender, String arg) {
        if (!sky.storageReady()) {
            sender.sendMessage(sky.message("loading"));
            return;
        }
        if ("list".equalsIgnoreCase(arg)) {
            reply(sender, sky.storage().archive().listAsync(), files ->
                    (files.isEmpty() ? sky.message("admin-no-backups")
                            : Component.text(String.join("\n", files))).colorIfAbsent(NamedTextColor.AQUA));
            return;
        }
        if (!sky.ready() || sky.storage().archive().busy()) {
            sender.sendMessage(sky.message("backup-busy"));
            return;
        }
        int retain = sky.config().storage().backupRetain();
        var archive = sky.storage().archive().captureAsync(retain, sky.storage()::flushAsync);
        reply(sender, archive, file -> success("archived", file));
    }

    private void restore(CommandSender sender, String file) {
        if (!sky.storageReady()) {
            sender.sendMessage(sky.message("loading"));
            return;
        }
        if (file.isBlank()) throw new SkyProblem("errors.invalid");
        ui.commands.confirmAdmin(sender, ui.commands.adminCommand("restore"), sky.message("admin-restore-confirm", file),
                user -> reply(user, sky.storage().archive().requestRestoreAsync(file),
                        ignored -> sky.message("admin-restore-queued", file).colorIfAbsent(NamedTextColor.YELLOW)));
    }

    private void listDeleted(CommandSender sender, String arg) {
        sky.db().readAsync(sky.repository().store::softDeleted).handle((list, ex) -> {
            if (ex != null) {
                sky.log(ex);
                return sky.message("admin-deleted-failed").colorIfAbsent(NamedTextColor.RED);
            }
            if (list.isEmpty()) return sky.message("admin-no-deleted").colorIfAbsent(NamedTextColor.GRAY);
            return Component.join(JoinConfiguration.newlines(), list.stream().map(island ->
                    sky.message("admin-deleted-row", island.id(), island.name(), sky.feedback.displayName(island.owner()),
                            island.area().sizeChunks()).colorIfAbsent(NamedTextColor.AQUA)).toList());
        }).thenAccept(sky.plugin.scheduler().replyTo(sender));
    }

    static UUID parseUuid(String raw) {
        UUID id = SkyPlayers.parseId(raw);
        if (id == null) throw new SkyProblem("errors.invalid");
        return id;
    }

    static int parseInt(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new SkyProblem("errors.invalid");
        }
    }

    private void listQuarantined(CommandSender sender, String arg) {
        sky.db().readAsync(sky.repository().store::quarantined).handle((list, ex) -> {
            if (ex != null) {
                sky.log(ex);
                return sky.message("admin-deleted-failed").colorIfAbsent(NamedTextColor.RED);
            }
            if (list.isEmpty()) return sky.message("admin-no-quarantined").colorIfAbsent(NamedTextColor.GRAY);
            return Component.join(JoinConfiguration.newlines(), list.stream().map(row ->
                    sky.message("admin-quarantined-row", row.island().id(), row.island().name(),
                            sky.feedback.displayName(row.island().owner()), row.status().name())
                            .colorIfAbsent(NamedTextColor.GOLD)).toList());
        }).thenAccept(sky.plugin.scheduler().replyTo(sender));
    }

    private void recover(CommandSender sender, String arg) {
        UUID id = parseUuid(arg.split(" +")[0]);
        UUID actor = sender instanceof Player p ? p.getUniqueId() : null;
        reply(sender, sky.lifecycle.recoverQuarantined(id, actor), ignored -> success("admin-recovered-island", id));
    }

    private void undelete(CommandSender sender, String arg) {
        UUID id = parseUuid(arg.split(" +")[0]);
        UUID actor = sender instanceof Player p ? p.getUniqueId() : null;
        reply(sender, sky.lifecycle.undelete(id, actor), ignored -> success("admin-restored-island", id));
    }

    static boolean toggle(String value) {
        return switch (value.toLowerCase(java.util.Locale.ROOT)) {
            case "on", "true" -> true;
            case "off", "false" -> false;
            default -> throw new SkyProblem("errors.invalid");
        };
    }

    private void audit(CommandSender sender, String arg) {
        String[] parts = arg.strip().split(" +");
        int limit = parts.length == 2 ? parseInt(parts[1]) : 10;
        if (parts.length > 2 || parts[0].isEmpty() || limit < 1 || limit > 100) throw new SkyProblem("errors.invalid");
        var rows = sky.resolvePlayerId(parts[0]).thenCompose(player -> sky.audit().recent(player, limit));
        reply(sender, rows, events -> events.isEmpty() ? sky.message("admin-audit-empty") :
                Component.join(JoinConfiguration.newlines(), events.stream().map(event -> sky.message("admin-audit-row",
                        java.time.Instant.ofEpochMilli(event.timestamp()).toString(), event.action(), event.island(),
                        event.actor() == null ? "-" : sky.feedback.displayName(event.actor()),
                        event.target() == null ? "-" : sky.feedback.displayName(event.target()),
                        Component.text(event.detail().replace('\n', ' ').replace('\r', ' ')))).toList()));
    }

    private void info(CommandSender sender, String arg) {
        if (arg.isBlank()) {
            sender.sendMessage(status(sender));
            return;
        }
        Player p = viewer(sender);
        reply(sender, resolveTarget(sender, arg), island -> {
            var a = island.area();
            return sky.message("admin-info",
                    island.name(), island.id(), sky.feedback.displayName(island.owner()), island.blueprint(),
                    a.sizeChunks(), sky.members(island.id()).size(),
                    worldAccessSummary(p, island.id()),
                    a.centerX(), a.centerZ()).colorIfAbsent(NamedTextColor.AQUA);
        });
    }

    private String worldAccessSummary(@org.jspecify.annotations.Nullable Player viewer, UUID islandId) {
        List<String> parts = new ArrayList<>();
        for (String worldKey : sky.worldDirectory.keys()) {
            String state = sky.text(viewer, sky.locked(islandId, worldKey) ? "menus.private" : "menus.public");
            parts.add(sky.labels.worldLabel(viewer, worldKey) + "=" + state);
        }
        return String.join(", ", parts);
    }

    private void tp(CommandSender sender, String arg) {
        Player admin = requirePlayer(sender);
        String[] parts = arg.split(" +", 2);
        target(sender, parts[0], island -> reply(sender,
                sky.travel.admin(admin, island, parts.length == 1 ? "" : parts[1]),
                ok -> sky.message(Boolean.TRUE.equals(ok) ? "done" : "cancelled")));
    }

    private void size(CommandSender sender, String arg) {
        String[] parts = arg.split(" +");
        if (parts.length == 0 || parts[0].isBlank()) throw new SkyProblem("errors.invalid");
        int chunks = parseInt(parts[parts.length - 1]);
        String target = parts.length > 1 ? parts[0] : "";
        UUID actor = sender instanceof Player p ? p.getUniqueId() : null;
        var change = resolveTarget(sender, target).thenCompose(island -> sky.resize(island.id(), chunks, actor));
        reply(sender, change, updated -> success("admin-resized", chunks));
    }

    private static @org.jspecify.annotations.Nullable Player viewer(CommandSender sender) {
        return sender instanceof Player p ? p : null;
    }

    CompletableFuture<Island> resolveTarget(CommandSender sender, String target) {
        if (target.isBlank()) {
            Player p = requirePlayer(sender);
            Island standing = sky.at(p.getLocation());
            if (standing == null) standing = sky.member(p.getUniqueId());
            if (standing == null) return CompletableFuture.failedFuture(new SkyProblem("errors.stand"));
            return CompletableFuture.completedFuture(standing);
        }
        UUID id = SkyPlayers.parseId(target);
        if (id != null) {
            Island byId = sky.island(id);
            Island found = byId != null ? byId : sky.member(id);
            return found != null ? CompletableFuture.completedFuture(found)
                    : CompletableFuture.failedFuture(new SkyProblem("errors.unknown"));
        }
        return sky.findPlayerByName(target).thenApply(uid -> {
            if (uid == null) throw new SkyProblem("errors.player", target);
            Island found = sky.member(uid);
            if (found == null) throw new SkyProblem("errors.unknown");
            return found;
        });
    }

    private void why(CommandSender sender, String arg) {
        Player viewer = requirePlayer(sender);
        if (arg.isBlank() || arg.equalsIgnoreCase("trace")) {
            viewer.sendMessage(sky.message("why-switch", sky.presence.toggle(viewer, true)));
            return;
        }
        String[] parts = arg.split(" +");
        if (parts.length == 0 || parts[0].isBlank()) throw new SkyProblem("errors.invalid");
        Player subject = parts.length > 1 ? Bukkit.getPlayerExact(parts[0]) : viewer;
        if (subject == null) throw new SkyProblem("errors.online");
        evaluateWhy(viewer, subject, parts[parts.length - 1]);
    }

    private void evaluateWhy(Player viewer, Player subject, String key) {
        Island at = sky.at(viewer.getLocation());
        if (at == null) throw new SkyProblem("errors.stand");
        String worldKey = sky.worldDirectory.canonicalKey(viewer.getWorld());
        if (worldKey == null) throw new SkyProblem("errors.world");
        sky.flags.id(key);
        if ("environment".equals(key)) throw new SkyProblem("errors.invalid");
        sky.repository().load(at.id()).thenAccept(data -> {
            if (!sky.presence.current(viewer) || !viewer.hasPermission("aethersky.admin")) return;
            if (!sky.presence.current(subject)) throw new SkyProblem("errors.online");
            renderWhy(viewer, subject, at, data, worldKey, key);
        }).exceptionally(error -> sky.feedback.failure(viewer, error));
    }

    private void renderWhy(Player viewer, Player subject, Island at, IslandData data, String worldKey, String key) {
        UUID actor = subject.getUniqueId();
        boolean frozen = !sky.repository().directory.active(at.id());
        var state = java.util.Objects.requireNonNull(sky.flags.currentState());
        var flag = state.flags().get(key);
        if (flag == null) throw new SkyProblem("errors.flag", key);
        var policy = state.policy(worldKey);
        var access = data.world(worldKey);
        boolean allowed = !frozen && policy.denied(data, worldKey, actor, flag, null) == null;
        boolean bypass = !frozen && !allowed && flag.domain() == FlagDomain.WORLD
                && (!flag.rule() || policy.rule(access, flag)) && sky.presence.bypass(subject);
        String reason = frozen ? sky.text(viewer, "access.frozen")
                : bypass ? sky.text(viewer, "access.bypass") : diagnoseReason(viewer, actor, data, worldKey, policy, flag);
        allowed |= bypass;
        viewer.sendMessage(sky.message("access.diagnosis",
                sky.labels.templateName(viewer, data, data.template(actor)),
                sky.labels.flagLabel(viewer, key),
                sky.message(allowed ? "yes" : "no"),
                reason,
                sky.labels.worldLabel(viewer, worldKey),
                at.id()));
    }

    private String diagnoseReason(Player viewer, UUID actor, IslandData data, String worldKey,
                                  IslandPolicy policy, Flag flag) {
        if (policy.serverDenied(flag)) return sky.text(viewer, "access.from-server");
        if (!sky.flags.mayEnter(data, worldKey, actor)) {
            return sky.text(viewer, data.bans().contains(actor) ? "access.banned" : "access.from-lock");
        }
        String target = "rule";
        if (!flag.rule()) {
            boolean member = data.members().containsKey(actor);
            if (!member && flag.membersOnly()) return sky.text(viewer, "access.formal");
            if (data.owner().equals(actor)) return sky.labels.templateName(viewer, "owner");
            target = member ? actor.toString() : data.template(actor);
        }
        var scope = PermissionScope.of(sky.flags, data, worldKey, target);
        return sky.labels.origin(viewer, scope, scope.explain(flag));
    }

    private Component success(String key, Object value) {
        return sky.message(key, value).colorIfAbsent(NamedTextColor.GREEN);
    }
}
