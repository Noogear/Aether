package com.aether.sky.app;

import com.aether.core.kernel.ReloadReport;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import com.aether.sky.api.SkyProblem;
import net.kyori.adventure.text.Component;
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

    String status(CommandSender sender) {
        Player p = sender instanceof Player player ? player : null;
        Throwable err = sky.bootstrap.startupError();
        String state = sky.ready() ? sky.text(p, "ready")
                : err != null ? sky.text(p, "error", err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage())
                : sky.text(p, "standby");
        return sky.text(p, "status", state,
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

    private void reload(CommandSender sender) {
        sky.plugin.reloadComponentsAsync().whenCompleteAsync((report, ex) -> {
            if (ex != null) reportFailure(sender, ex);
            else reportReload(sender, report);
        }, sky.plugin.scheduler().replies(sender));
    }

    private void reportReload(CommandSender sender, ReloadReport report) {
        Player p = viewer(sender);
        if (report instanceof ReloadReport.Success ok) {
            sender.sendMessage(Component.text(sky.text(p, "admin-reloaded", ok.reloadedCount(), ok.elapsedNanos() / 1_000_000L), NamedTextColor.GREEN));
        } else if (report instanceof ReloadReport.Failure fail) {
            sender.sendMessage(Component.text(sky.text(p, "admin-reload-failed", fail.phase(), String.join("; ", fail.errors())), NamedTextColor.RED));
        }
    }

    private void reloadBlueprints(CommandSender sender, String arg) {
        Player p = viewer(sender);
        sky.blueprints.load().whenCompleteAsync((v, ex) -> {
            if (ex != null) {
                sky.log(ex);
                sender.sendMessage(Component.text(sky.text(p, "admin-blueprints-failed", String.valueOf(ex.getMessage())), NamedTextColor.RED));
            } else {
                sender.sendMessage(Component.text(sky.text(p, "admin-blueprints-reloaded", sky.blueprints.catalog().size()), NamedTextColor.GREEN));
            }
        }, sky.plugin.scheduler().replies(sender));
    }

    private void backup(CommandSender sender, String arg) {
        Player p = viewer(sender);
        if (sky.storage == null) {
            sender.sendMessage(sky.text(p, "loading"));
            return;
        }
        if ("list".equalsIgnoreCase(arg)) {
            sky.plugin.io(BackgroundIoExecutor.IoDomain.DISK).supply(sky.storage().archive()::list)
                    .whenCompleteAsync((files, error) -> {
                        if (error != null) reportFailure(sender, error);
                        else sender.sendMessage(Component.text(files.isEmpty()
                                ? sky.text(p, "admin-no-backups") : String.join("\n", files), NamedTextColor.AQUA));
                    }, sky.plugin.scheduler().replies(sender));
            return;
        }
        if (!sky.ready() || !archiving.compareAndSet(false, true)) {
            sender.sendMessage(sky.text(p, "backup-busy"));
            return;
        }
        int retain = sky.config.storage().backupRetain();
        var bank = AetherServiceHub.find(IslandBankService.class);
        var books = bank == null ? CompletableFuture.completedFuture(0) : bank.flushContributions();
        CompletableFuture.allOf(sky.storage().players().store.flushAsync(), sky.storage().journal().flushAll(), books)
                .thenCompose(v -> sky.db().readAsync(s -> sky.storage().archive().capture(s, retain)))
                .whenComplete((file, failure) -> archiving.set(false))
                .whenCompleteAsync((file, failure) -> {
                    if (failure != null) sky.log(failure);
                    sender.sendMessage(failure == null ? sky.text(p, "archived", file) : sky.text(p, "errors.failed"));
                }, sky.plugin.scheduler().replies(sender));
    }

    private void restore(CommandSender sender, String file) {
        if (sky.storage == null) {
            sender.sendMessage(sky.text(viewer(sender), "loading"));
            return;
        }
        sky.plugin.io(BackgroundIoExecutor.IoDomain.DISK).run(() -> sky.storage().archive().requestRestore(file))
                .whenCompleteAsync((v, error) -> {
                    if (error != null) reportFailure(sender, error);
                    else sender.sendMessage(Component.text(sky.text(viewer(sender), "admin-restore-queued", file), NamedTextColor.YELLOW));
                }, sky.plugin.scheduler().replies(sender));
    }

    private void listDeleted(CommandSender sender, String arg) {
        Player p = viewer(sender);
        sky.db().readAsync(sky.repo.store::softDeleted).whenCompleteAsync((list, ex) -> {
            if (ex != null) {
                sky.log(ex);
                sender.sendMessage(Component.text(sky.text(p, "admin-deleted-failed"), NamedTextColor.RED));
                return;
            }
            if (list.isEmpty()) {
                sender.sendMessage(Component.text(sky.text(p, "admin-no-deleted"), NamedTextColor.GRAY));
                return;
            }
            for (Island island : list) {
                sender.sendMessage(Component.text(sky.text(p, "admin-deleted-row",
                        island.id(), island.name(), sky.team.playerName(island.owner()), island.area().sizeChunks()), NamedTextColor.AQUA));
            }
        }, sky.plugin.scheduler().replies(sender));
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

    private void undelete(CommandSender sender, String arg) {
        UUID id = parseUuid(arg.split(" +")[0]);
        sky.lifecycle.undelete(id).whenCompleteAsync((data, ex) ->
                report(sender, ex, sky.text(viewer(sender), "admin-restored-island", id)), sky.plugin.scheduler().replies(sender));
    }

    private void purge(CommandSender sender, String arg) {
        UUID id = parseUuid(arg.split(" +")[0]);
        if (sender instanceof Player p) {
            sky.commands.confirm(p, sky.text(p, "purge"), sky.text(p, "menus.purge-info", id),
                    () -> sky.commands.done(p, sky.lifecycle.purge(id)));
        } else {
            sky.lifecycle.purge(id).whenCompleteAsync((v, ex) ->
                    report(sender, ex, sky.text(null, "admin-purged-island", id)), sky.plugin.scheduler().replies(sender));
        }
    }

    private void info(CommandSender sender, String arg) {
        Player p = viewer(sender);
        resolveTarget(sender, arg).whenCompleteAsync((island, failure) -> {
            if (failure != null) {
                reportFailure(sender, failure);
                return;
            }
            var a = island.area();
            sender.sendMessage(Component.text(sky.text(p, "admin-info",
                    island.name(), island.id(), sky.team.playerName(island.owner()), island.blueprint(),
                    a.sizeChunks(), sky.members(island.id()).size(),
                    worldAccessSummary(p, island.id()),
                    a.centerX(), a.centerZ()), NamedTextColor.AQUA));
        }, sky.plugin.scheduler().replies(sender));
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
        resolveTarget(sender, arg)
                .thenCompose(island -> sky.repo.load(island.id()))
                .thenCompose(data -> sky.lifecycle.home(admin, data, "", false))
                .whenCompleteAsync((ok, ex) -> {
                    if (ex != null) sky.commands.failure(admin, ex);
                    else admin.sendMessage(sky.message(admin, Boolean.TRUE.equals(ok) ? "done" : "cancelled"));
                }, sky.plugin.scheduler().replies(sender));
    }

    private void size(CommandSender sender, String arg) {
        String[] parts = arg.split(" +");
        if (parts.length == 0 || parts[0].isBlank()) throw new SkyProblem("errors.invalid");
        int chunks = parseInt(parts[parts.length - 1]);
        String target = parts.length > 1 ? parts[0] : "";
        resolveTarget(sender, target)
                .thenCompose(island -> sky.resize(island.id(), chunks, sender instanceof Player p ? p.getUniqueId() : null))
                .whenCompleteAsync((updated, ex) -> report(sender, ex, sky.text(viewer(sender), "admin-resized", chunks)),
                        sky.plugin.scheduler().replies(sender));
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
        IslandData cached = sky.repo.cached(at.id());
        if (cached != null) {
            renderWhy(viewer, subject, at, cached, worldKey, key);
            return;
        }
        sky.repo.load(at.id()).whenCompleteAsync((loaded, ex) -> {
            if (ex != null) reportFailure(viewer, ex);
            else renderWhy(viewer, subject, at, loaded, worldKey, key);
        }, sky.plugin.scheduler().replies(viewer));
    }

    private void renderWhy(Player viewer, Player subject, Island at, IslandData data, String worldKey, String key) {
        UUID actor = subject.getUniqueId();
        boolean frozen = sky.lifecycle.frozen.contains(at.id());
        boolean worldScoped = sky.flags.isWorldScoped(key);
        boolean allowed = !frozen && sky.flags.allowed(data, worldScoped ? worldKey : null, actor, key);
        boolean bypass = !frozen && !allowed && worldScoped && sky.gate.bypass(subject, data, worldKey, key);
        String reason = frozen ? sky.text(viewer, "access.frozen")
                : bypass ? sky.text(viewer, "access.bypass") : diagnoseReason(viewer, subject, data, worldKey, key);
        allowed |= bypass;
        viewer.sendMessage(sky.text(viewer, "access.diagnosis",
                sky.roleName(viewer, data.role(actor)),
                sky.flagLabel(viewer, key),
                sky.text(viewer, allowed ? "yes" : "no"),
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
        if (data.owner.equals(actor)) return sky.roleName(viewer, "owner");
        String target = data.members.containsKey(actor) ? actor.toString() : data.role(actor);
        var scope = PermissionScope.of(sky.flags, data, worldKey, target);
        return scope.origin(sky, viewer, scope.explain(key));
    }

    private void report(CommandSender sender, @org.jspecify.annotations.Nullable Throwable ex, String success) {
        if (ex != null) reportFailure(sender, ex);
        else sender.sendMessage(Component.text(success, NamedTextColor.GREEN));
    }

    private Void reportFailure(CommandSender sender, Throwable ex) {
        return sky.commands.failure(sender, ex);
    }
}
