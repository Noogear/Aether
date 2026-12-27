package com.aether.sky.app;

import com.aether.core.kernel.ReloadReport;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.regex.Pattern;

final class SkyAdminCommands {
    static final Set<String> WORKS_BEFORE_READY = Set.of("reload", "backup", "restore", "reloadblueprints");
    static final Pattern UUID_TEXT =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final SkyRuntime sky;
    private final AtomicBoolean archiving = new AtomicBoolean();

    SkyAdminCommands(SkyRuntime sky) {
        this.sky = sky;
    }

    void install(SkyCommands cmd) {
        cmd.admin("reload", (sender, arg) -> reload(sender));
        cmd.admin("setspawn", (sender, arg) -> sky.skyWorlds.setSpawn(requirePlayer(sender)));
        cmd.admin("wand", (sender, arg) -> sky.blueprints.wand(requirePlayer(sender)));
        cmd.admin("saveblueprint", (sender, arg) -> sky.blueprints.save(requirePlayer(sender), arg));
        cmd.admin("import", (sender, arg) -> sky.blueprints.importFile(requirePlayer(sender), arg));
        cmd.admin("reloadblueprints", this::reloadBlueprints);
        cmd.admin("backup", this::backup, sender -> List.of("list"));
        cmd.admin("restore", this::restore, sender -> sky.storage == null ? List.of() : sky.storage().archive().suggestions());
        cmd.admin("listdeleted", this::listDeleted);
        cmd.admin("quarantined", this::listQuarantined);
        cmd.admin("recover", this::recover);
        cmd.admin("undelete", this::undelete);
        cmd.admin("purge", this::purge);
        cmd.admin("info", this::info, this::onlineNames);
        cmd.admin("tp", this::tp, this::onlineNames);
        cmd.admin("size", this::size, this::onlineNames);
        cmd.admin("why", this::why, this::whySuggestions);
    }

    private List<String> whySuggestions(CommandSender sender) {
        List<String> out = new ArrayList<>(onlineNames(sender));
        for (String key : sky.flags.keys()) {
            if (!"environment".equals(key)) out.add(key);
        }
        return out;
    }

    Component status(CommandSender sender) {
        Player p = sender instanceof Player player ? player : null;
        Throwable err = sky.bootstrap.startupError();
        Component state = sky.ready() ? sky.message("ready")
                : err != null ? sky.message("error", err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage())
                : sky.message("standby");
        return sky.message("status", state,
                String.join(sky.text(p, "divider"), sky.commands.adminCommands()));
    }

    private List<String> onlineNames(CommandSender sender) {
        Player viewer = viewer(sender);
        var visibility = sky.plugin.get(com.aether.gameplay.player.PlayerVisibilityService.class);
        return sky.presence.players().stream()
                .filter(p -> viewer == null || visibility.canSee(viewer, p))
                .map(Player::getName).toList();
    }

    private static Player requirePlayer(CommandSender sender) {
        if (sender instanceof Player p) return p;
        throw new SkyProblem("player-only");
    }

    private <T> void reply(CommandSender sender, CompletableFuture<T> work, Function<T, Component> message) {
        work.thenApply(message)
                .exceptionally(error -> sky.commands.errorMessage(sender, error))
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
            return sky.message("admin-blueprints-reloaded", sky.blueprints.catalog().size()).colorIfAbsent(NamedTextColor.GREEN);
        }).thenAccept(sky.plugin.scheduler().replyTo(sender));
    }

    private void backup(CommandSender sender, String arg) {
        if (sky.storage == null) {
            sender.sendMessage(sky.message("loading"));
            return;
        }
        if ("list".equalsIgnoreCase(arg)) {
            reply(sender, sky.bootstrap.archiveIo.supply(sky.storage().archive()::list), files ->
                    (files.isEmpty() ? sky.message("admin-no-backups")
                            : Component.text(String.join("\n", files))).colorIfAbsent(NamedTextColor.AQUA));
            return;
        }
        if (!sky.ready() || !archiving.compareAndSet(false, true)) {
            sender.sendMessage(sky.message("backup-busy"));
            return;
        }
        int retain = sky.config.storage().backupRetain();
        CompletableFuture<String> archive;
        try {
            archive = sky.storage().players().store.flushAsync()
                    .thenCompose(v -> sky.bootstrap.archiveIo.supply(() ->
                            sky.db().readSnapshot(s -> sky.storage().archive().capture(s, retain))))
                    .whenComplete((file, failure) -> archiving.set(false));
        } catch (RuntimeException | Error rejected) {
            archiving.set(false);
            throw rejected;
        }
        reply(sender, archive, file -> success("archived", file));
    }

    private void restore(CommandSender sender, String file) {
        if (sky.storage == null) {
            sender.sendMessage(sky.message("loading"));
            return;
        }
        reply(sender, sky.bootstrap.archiveIo.run(() -> sky.storage().archive().requestRestore(file)),
                ignored -> sky.message("admin-restore-queued", file).colorIfAbsent(NamedTextColor.YELLOW));
    }

    private void listDeleted(CommandSender sender, String arg) {
        sky.db().readAsync(sky.repo.store::softDeleted).handle((list, ex) -> {
            if (ex != null) {
                sky.log(ex);
                return sky.message("admin-deleted-failed").colorIfAbsent(NamedTextColor.RED);
            }
            if (list.isEmpty()) return sky.message("admin-no-deleted").colorIfAbsent(NamedTextColor.GRAY);
            return Component.join(JoinConfiguration.newlines(), list.stream().map(island ->
                    sky.message("admin-deleted-row", island.id(), island.name(), sky.team.playerName(island.owner()),
                            island.area().sizeChunks()).colorIfAbsent(NamedTextColor.AQUA)).toList());
        }).thenAccept(sky.plugin.scheduler().replyTo(sender));
    }

    private static UUID parseUuid(String raw) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ex) {
            throw new SkyProblem("errors.invalid");
        }
    }

    private static int parseInt(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new SkyProblem("errors.invalid");
        }
    }

    private void listQuarantined(CommandSender sender, String arg) {
        sky.db().readAsync(sky.repo.store::quarantined).handle((list, ex) -> {
            if (ex != null) {
                sky.log(ex);
                return sky.message("admin-deleted-failed").colorIfAbsent(NamedTextColor.RED);
            }
            if (list.isEmpty()) return sky.message("admin-no-quarantined").colorIfAbsent(NamedTextColor.GRAY);
            return Component.join(JoinConfiguration.newlines(), list.stream().map(row ->
                    sky.message("admin-quarantined-row", row.island().id(), row.island().name(),
                            sky.team.playerName(row.island().owner()), row.status().name())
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

    private void purge(CommandSender sender, String arg) {
        UUID id = parseUuid(arg.split(" +")[0]);
        UUID actor = sender instanceof Player p ? p.getUniqueId() : null;
        if (sender instanceof Player p) {
            sky.commands.confirm(p, sky.text(p, "purge"), sky.message("menus.purge-info", id),
                    () -> sky.commands.done(p, sky.lifecycle.purge(id, actor)));
        } else {
            reply(sender, sky.lifecycle.purge(id, actor), ignored -> success("admin-purged-island", id));
        }
    }

    private void info(CommandSender sender, String arg) {
        Player p = viewer(sender);
        reply(sender, resolveTarget(sender, arg), island -> {
            var a = island.area();
            return sky.message("admin-info",
                    island.name(), island.id(), sky.team.playerName(island.owner()), island.blueprint(),
                    a.sizeChunks(), sky.members(island.id()).size(),
                    worldAccessSummary(p, island.id()),
                    a.centerX(), a.centerZ()).colorIfAbsent(NamedTextColor.AQUA);
        });
    }

    private String worldAccessSummary(@org.jspecify.annotations.Nullable Player viewer, UUID islandId) {
        List<String> parts = new ArrayList<>();
        for (String worldKey : sky.skyWorlds.keys()) {
            String state = sky.text(viewer, sky.locked(islandId, worldKey) ? "menus.private" : "menus.public");
            parts.add(sky.skyWorlds.label(viewer, worldKey) + "=" + state);
        }
        return String.join(", ", parts);
    }

    private void tp(CommandSender sender, String arg) {
        Player admin = requirePlayer(sender);
        var travel = resolveTarget(sender, arg)
                .thenCompose(island -> sky.repo.load(island.id()))
                .thenCompose(data -> sky.lifecycle.home(admin, data, "", false));
        reply(sender, travel, ok -> sky.message(Boolean.TRUE.equals(ok) ? "done" : "cancelled"));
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

    private CompletableFuture<Island> resolveTarget(CommandSender sender, String target) {
        if (target.isBlank()) {
            Player p = requirePlayer(sender);
            Island standing = sky.at(p.getLocation());
            if (standing == null) standing = sky.member(p.getUniqueId());
            if (standing == null) return CompletableFuture.failedFuture(new SkyProblem("errors.stand"));
            return CompletableFuture.completedFuture(standing);
        }
        if (UUID_TEXT.matcher(target).matches()) {
            UUID id = UUID.fromString(target);
            Island byId = sky.island(id);
            Island found = byId != null ? byId : sky.member(id);
            return found != null ? CompletableFuture.completedFuture(found)
                    : CompletableFuture.failedFuture(new SkyProblem("errors.unknown"));
        }
        return sky.team.resolve(target).thenApply(uid -> {
            Island found = sky.member(uid);
            if (found == null) throw new SkyProblem("errors.unknown");
            return found;
        });
    }

    private void why(CommandSender sender, String arg) {
        Player viewer = requirePlayer(sender);
        String[] parts = arg.split(" +");
        if (parts.length == 0 || parts[0].isBlank()) throw new SkyProblem("errors.invalid");
        Player subject = parts.length > 1 ? Bukkit.getPlayerExact(parts[0]) : viewer;
        if (subject == null) throw new SkyProblem("errors.online");
        evaluateWhy(viewer, subject, parts[parts.length - 1]);
    }

    private void evaluateWhy(Player viewer, Player subject, String key) {
        Island at = sky.at(viewer.getLocation());
        if (at == null) throw new SkyProblem("errors.stand");
        String worldKey = sky.skyWorlds.canonicalKey(viewer.getWorld());
        if (worldKey == null) throw new SkyProblem("errors.world");
        sky.flags.id(key);
        if ("environment".equals(key)) throw new SkyProblem("errors.invalid");
        sky.repo.load(at.id()).thenAccept(data -> {
            if (!sky.presence.current(viewer) || !viewer.hasPermission("aethersky.admin")) return;
            if (!sky.presence.current(subject)) throw new SkyProblem("errors.online");
            renderWhy(viewer, subject, at, data, worldKey, key);
        }).exceptionally(error -> sky.commands.failure(viewer, error));
    }

    private void renderWhy(Player viewer, Player subject, Island at, IslandData data, String worldKey, String key) {
        UUID actor = subject.getUniqueId();
        boolean frozen = !sky.repo.directory.active(at.id());
        var state = java.util.Objects.requireNonNull(sky.flags.currentState());
        var flag = state.flags().get(key);
        if (flag == null) throw new SkyProblem("errors.flag", key);
        var policy = state.policy(worldKey);
        var access = data.world(worldKey);
        boolean allowed = !frozen && policy.denied(data, access, actor, flag, null) == null;
        boolean bypass = !frozen && !allowed && flag.domain() == FlagDomain.WORLD
                && sky.gate.bypass(subject, data, access, policy, flag);
        String reason = frozen ? sky.text(viewer, "access.frozen")
                : bypass ? sky.text(viewer, "access.bypass") : diagnoseReason(viewer, subject, data, worldKey, key);
        allowed |= bypass;
        viewer.sendMessage(sky.message("access.diagnosis",
                sky.labels.roleName(viewer, data.role(actor)),
                sky.labels.flagLabel(viewer, key),
                sky.message(allowed ? "yes" : "no"),
                reason,
                sky.skyWorlds.label(viewer, worldKey),
                at.id()));
    }

    private String diagnoseReason(Player viewer, Player subject, IslandData data, String worldKey, String key) {
        UUID actor = subject.getUniqueId();
        if (sky.flags.isServerDenied(worldKey, key)) return sky.text(viewer, "access.from-server");
        if (!data.mayEnter(worldKey, actor, sky.flags)) {
            return sky.text(viewer, data.bans.contains(actor) ? "access.banned" : "access.from-lock");
        }
        if (sky.flags.environment(key)) {
            var scope = PermissionScope.of(sky.flags, data, worldKey, "rule");
            return scope.origin(sky, viewer, scope.explain(key));
        }
        if (!data.members.containsKey(actor) && sky.flags.restricted(key)) return sky.text(viewer, "access.formal");
        if (data.owner.equals(actor)) return sky.labels.roleName(viewer, "owner");
        String target = data.members.containsKey(actor) ? actor.toString() : data.role(actor);
        var scope = PermissionScope.of(sky.flags, data, worldKey, target);
        return scope.origin(sky, viewer, scope.explain(key));
    }

    private Component success(String key, Object value) {
        return sky.message(key, value).colorIfAbsent(NamedTextColor.GREEN);
    }
}
