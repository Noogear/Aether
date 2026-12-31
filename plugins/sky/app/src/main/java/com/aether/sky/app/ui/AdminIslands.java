package com.aether.sky.app.ui;

import com.aether.engine.session.SessionRegistry;
import com.aether.gameplay.teleport.SafeTeleportService;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandSpot;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.runtime.IslandAdministration;
import com.aether.sky.app.runtime.IslandRetention;
import com.aether.sky.app.runtime.SkyRuntime;
import com.aether.sky.app.ui.AdminBranch.Verb;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static com.aether.sky.app.ui.AdminCommands.actor;
import static com.aether.sky.app.ui.AdminCommands.parseInt;
import static com.aether.sky.app.ui.AdminCommands.requirePlayer;

final class AdminIslands {
    private final AdminCommands admin;
    private final SkyRuntime sky;
    private final SkyCommandRouter cmd;
    private final IslandAdministration operations;
    private final TeamCommands team;

    AdminIslands(AdminCommands admin) {
        this.admin = admin;
        sky = admin.sky;
        cmd = admin.ui.commands;
        team = admin.ui.team;
        operations = new IslandAdministration(sky);
    }

    void install(SkyCommandRouter router) {
        router.islandAdmin(AdminBranch.PURGE, this::purge);
        router.islandAdmin(AdminBranch.CREATE, this::create);
        router.islandAdmin(AdminBranch.SNAPSHOT, this::snapshot);
        for (var op : List.of(AdminBranch.DELETE, AdminBranch.RESET, AdminBranch.EVACUATE, AdminBranch.RESETHOMES)) {
            router.islandAdmin(op, (sender, arg) -> destructive(sender, op, arg));
        }
        for (var op : List.of(AdminBranch.LOCK, AdminBranch.OPEN, AdminBranch.SETNAME, AdminBranch.SETDESC, AdminBranch.SETMAXSIZE)) {
            router.islandAdmin(op, (sender, arg) -> profile(sender, op, arg));
        }
        for (var op : AdminBranch.ROSTER) {
            router.islandAdmin(op, (sender, arg) -> roster(sender, op.id, arg));
        }
        router.islandAdmin(AdminBranch.HOME, this::home);
        router.admin("clearspawn", (sender, arg) -> cmd.done(sender, sky.spawn.clear(sky.storage().tables())));
        router.islandAdmin(AdminBranch.SPAWN, this::spawn);
        router.admin("safeloc", this::safe);
    }

    private void purge(CommandSender sender, String arg) {
        String[] a = parts(arg, 1, 3);
        if (a[0].equalsIgnoreCase(Verb.PROTECT.id)) {
            protect(sender, a, actor(sender));
            return;
        }
        if (a.length != 1) throw new SkyProblem("errors.invalid");
        String title = cmd.adminCommand("purge");
        if (a[0].matches("[0-9]+")) {
            int days = parseInt(a[0]);
            if (days < 1 || days > 36500) throw new SkyProblem("errors.invalid");
            cmd.confirmAdmin(sender, title, sky.message("purge-inactive", days), user ->
                    admin.reply(user, sky.storage().retention().run(days, 0, actor(user)), n -> sky.message("purge-count", n)));
        } else {
            UUID id = AdminCommands.parseUuid(a[0]);
            var store = sky.repository().store;
            cmd.afterAdminLookup(sender, sky.db().readAsync(s -> store.purgeTarget(s, id)), expected ->
                    cmd.confirmAdmin(sender, title, sky.message("menus.purge-info", id), user ->
                            admin.reply(user, sky.lifecycle.purge(expected, actor(user)), ignored -> sky.message("admin-purged-island", id))));
        }
    }

    private void protect(CommandSender sender, String[] a, @org.jspecify.annotations.Nullable UUID actor) {
        if (a.length > 3) throw new SkyProblem("errors.invalid");
        var work = admin.resolveTarget(sender, a.length > 1 ? a[1] : "").thenCompose(island ->
                sky.repository().edit(island.id(), actor, Kind.SETTINGS, d -> {
                    boolean protect = a.length < 3 ? !d.meta().containsKey(IslandRetention.PROTECTED) : AdminCommands.toggle(a[2]);
                    if (protect) d.meta().put(IslandRetention.PROTECTED, "true");
                    else d.meta().remove(IslandRetention.PROTECTED);
                }));
        admin.reply(sender, work, d -> sky.message("purge-protected", d.view().displayName(), d.meta().containsKey(IslandRetention.PROTECTED)));
    }

    private void create(CommandSender sender, String arg) {
        String[] a = parts(arg, 1, 2);
        String id = a.length == 2 ? a[1] : "";
        var op = actor(sender);
        cmd.done(sender, sky.resolvePlayerId(a[0]).thenCompose(owner -> operations.create(owner, id, op)));
    }

    private void destructive(CommandSender sender, AdminBranch op, String arg) {
        String[] a = parts(arg, 1, 2);
        String option = a.length == 1 ? "" : a[1];
        if (!option.isEmpty() && !(op == AdminBranch.DELETE && option.equals(Verb.HARD.id)) && op != AdminBranch.RESET) {
            throw new SkyProblem("errors.invalid");
        }
        admin.target(sender, a[0], island -> admin.confirm(sender, island,
                option.isEmpty() ? op.id : op.id + " " + option, user -> {
            var by = actor(user);
            cmd.done(user, switch (op) {
                case DELETE -> operations.delete(island, option.equals(Verb.HARD.id), by);
                case RESET -> operations.reset(island, option, by);
                case EVACUATE -> operations.evacuate(island, by);
                case RESETHOMES -> admin.edit(user, island, Kind.SETTINGS, d ->
                        d.resetHomes(IslandSpot.at(sky.placement.spawn(island, sky.worldDirectory.byName(sky.primaryWorld())))));
                default -> throw new SkyProblem("errors.invalid");
            });
        }));
    }

    private void profile(CommandSender sender, AdminBranch op, String arg) {
        String[] a = arg.split(" +", 2);
        if (a[0].isBlank()) throw new SkyProblem("errors.invalid");
        String value = a.length == 2 ? a[1] : "";
        Consumer<IslandData> edit = switch (op) {
            case SETNAME -> d -> d.rename(IslandSettingsCommands.checkedName(value));
            case SETDESC -> d -> d.describe(IslandSettingsCommands.checked(value, 100));
            case SETMAXSIZE -> d -> maximum(d, sky.repository().store.grid.checkedSize(parseInt(value)));
            case LOCK, OPEN -> d -> {
                boolean locked = op == AdminBranch.LOCK;
                if (value.isEmpty()) {
                    for (String world : sky.worldDirectory.keys()) sky.flags.ensureWorld(d, world).setLocked(locked);
                } else sky.flags.ensureWorld(d, sky.worldDirectory.requireCanonicalKey(value)).setLocked(locked);
            };
            default -> throw new SkyProblem("errors.invalid");
        };
        Kind kind = op == AdminBranch.SETNAME ? Kind.RENAME : Kind.SETTINGS;
        admin.target(sender, a[0], island -> cmd.done(sender, admin.edit(sender, island, kind, edit)));
    }

    static void maximum(IslandData data, int maximum) {
        var a = data.area();
        if (maximum < a.sizeChunks() || maximum > a.spacing()) throw new SkyProblem("errors.bounds");
        data.resize(new Island.Area(a.gridX(), a.gridZ(), a.spacing(), a.sizeChunks(), maximum, a.baseY()));
    }

    private void roster(CommandSender sender, String op, String arg) {
        String[] a = parts(arg, 2, 2);
        admin.target(sender, a[0], island -> {
            Consumer<CommandSender> execute = user -> cmd.done(user, sky.resolvePlayerId(a[1])
                    .thenCompose(target -> member(user, island, op, target)));
            if (op.equals("setowner") || op.equals("kick") || op.equals("ban")) {
                admin.confirm(sender, island, op + " " + a[1], execute);
            } else execute.accept(sender);
        });
    }

    private CompletableFuture<Void> member(CommandSender sender, Island island, String op, UUID id) {
        String action = op.equals("setowner") ? "transfer" : op;
        if (island.owner().equals(id)) throw new SkyProblem("errors.owner");
        var repo = sky.repository();
        return repo.withPlayerLock(id, () -> {
            boolean previous = sky.requireMembers(island).contains(id);
            boolean admit = action.equals("addmember") || action.equals("transfer") && !previous;
            var check = admit ? sky.db().readAsync(s -> repo.store.hasLockedMembership(s, id))
                    : CompletableFuture.completedFuture(false);
            return check.thenCompose(taken -> {
                if (taken) throw new SkyProblem("errors.already");
                return changeMember(sender, island, action, id, previous, admit);
            });
        });
    }

    private CompletableFuture<Void> changeMember(CommandSender sender, Island island, String action, UUID id,
                                                  boolean previous, boolean admit) {
        var kind = action.equals("transfer") ? Kind.TRANSFER : Kind.TEAM;
        return admin.edit(sender, island, kind, d -> {
            if (admit) {
                if (d.bans().contains(id) || sky.member(id) != null) throw new SkyProblem("errors.already");
                team.admit(d, id);
            }
            if (!action.equals("addmember")) team.change(action, new String[0], d.owner(), id, d);
        }).thenCompose(d -> {
            if (admit) sky.invitations.clearInbox(id);
            if (!action.equals("addmember")) return team.finishChange(action, id, d, previous);
            sky.notifyPlayer(id, "admin-added", island.displayName());
            return CompletableFuture.completedFuture(null);
        });
    }

    private void snapshot(CommandSender sender, String arg) {
        String[] a = parts(arg, 2, 3);
        String name = a.length == 3 ? a[2] : "";
        admin.target(sender, a[1], island -> {
            switch (AdminBranch.SNAPSHOT.require(a[0])) {
                case CREATE -> admin.reply(sender, operations.snapshot(island, name, actor(sender)),
                        label -> sky.message("admin-snapshot-label", label));
                case LIST -> admin.reply(sender, sky.snapshots.listMeta(island.id()), items ->
                        sky.message("admin-list", island.displayName(), String.join(", ", items.stream().map(m -> m.id()).toList())));
                case RESTORE, DELETE -> {
                    if (name.isBlank()) throw new SkyProblem("errors.invalid");
                    admin.confirm(sender, island, "snapshot " + a[0] + " " + name, user ->
                            cmd.done(user, a[0].equals(Verb.RESTORE.id) ? operations.restore(island, name, actor(user))
                                    : operations.remove(island, name, actor(user))));
                }
                default -> throw new SkyProblem("errors.invalid");
            }
        });
    }

    private void home(CommandSender sender, String arg) {
        String[] a = parts(arg, 2, 3);
        admin.target(sender, a[0], island -> {
            Verb verb = AdminBranch.HOME.require(a[1]);
            if (verb == Verb.LIST) {
                admin.reply(sender, sky.repository().load(island.id()), d -> sky.message("admin-list", island.displayName(),
                        String.join(", ", d.homes().keySet())));
                return;
            }
            String name = HomeCommands.homeName(a.length == 3 ? a[2] : "main");
            if (verb == Verb.DELETE) {
                admin.confirm(sender, island, "home delete " + name, user ->
                        cmd.done(user, admin.edit(user, island, Kind.SETTINGS, d -> {
                            if (name.equals("main") || name.equals(d.defaultHome(true))) throw new SkyProblem("errors.primary");
                            if (d.homes().remove(name) == null) throw new SkyProblem("errors.home");
                        })));
            } else if (verb == Verb.SET) setHome(sender, island, name);
            else throw new SkyProblem("errors.invalid");
        });
    }

    private void setHome(CommandSender sender, Island island, String name) {
        var player = requirePlayer(sender);
        var location = sky.plugin.scheduler().supplyOnEntity(player, () -> IslandSpot.capture(sky, island, player).location(sky));
        cmd.done(sender, location.thenCompose(target -> sky.teleports.find(target, SafeTeleportService.Options.COLUMN,
                (x, y, z) -> Math.floor(y) == target.getBlockY())).thenCompose(point -> {
            if (point == null) throw new SkyProblem("errors.home-location");
            return admin.edit(sender, island, Kind.SETTINGS, d -> {
                if (d.addsMemberHome(name) && d.homeCount() >= sky.cap(island, "homes", 3)) throw new SkyProblem("errors.homes");
                d.homes().put(name, IslandSpot.at(point));
            });
        }));
    }

    private void spawn(CommandSender sender, String arg) {
        var sessions = sky.plugin.get(SessionRegistry.class);
        var who = arg.isBlank() ? CompletableFuture.completedFuture(requirePlayer(sender).getUniqueId()) : sky.resolvePlayerId(arg);
        cmd.done(sender, who.thenCompose(id -> {
            Player player = sessions.onlinePlayer(id);
            if (player == null) throw new SkyProblem("errors.online");
            return sky.spawn.teleport(player);
        }).thenAccept(ok -> {
            if (!ok) throw new SkyProblem("errors.return");
        }));
    }

    private void safe(CommandSender sender, String arg) {
        var pos = requirePlayer(sender).getLocation();
        var options = sky.config().teleport().options(pos.getWorld().getEnvironment(), false, false);
        admin.reply(sender, sky.teleports.find(pos, new SafeTeleportService.Options(options.radius(), options.verticalRadius(),
                0, null, true, true, 0), (x, y, z) -> true), safe -> safe == null ? sky.message("cancelled")
                : sky.message("admin-safe", safe.getWorld().getName(), safe.getBlockX(), safe.getBlockY(), safe.getBlockZ()));
    }

    static String[] parts(String input, int min, int max) {
        var a = input.strip().split(" +");
        if (a.length < min || a.length > max || a[0].isBlank()) throw new SkyProblem("errors.invalid");
        return a;
    }
}
