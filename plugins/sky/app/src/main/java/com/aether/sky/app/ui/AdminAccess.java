package com.aether.sky.app.ui;

import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.permission.PermissionScope;
import com.aether.sky.app.runtime.SkyRuntime;
import com.aether.sky.domain.TriStateBitSet.Value;
import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.aether.sky.app.ui.AdminCommands.actor;
import static com.aether.sky.app.ui.AdminIslands.parts;

final class AdminAccess {
    private static final Set<String> INTERNAL = Set.of("rollback", "restore_from", "dimensions", "primary",
            "purge.protected", "coop.owner", "coop.team", "coop.notify", "time", "weather");
    private final AdminCommands admin;
    private final SkyRuntime sky;
    private final SkyCommandRouter cmd;

    AdminAccess(AdminCommands admin) {
        this.admin = admin;
        sky = admin.sky;
        cmd = admin.ui.commands;
    }

    void install(SkyCommandRouter router) {
        router.islandAdmin("role", this::template);
        router.islandAdmin("coop", this::coop);
        router.islandAdmin("meta", this::meta);
        router.islandAdmin("setting", (s, input) -> {
            String[] a = parts(input, 3, 4);
            admin.target(s, a[0], island -> flag(s, island, "rule", a, 1));
        });
        router.islandAdmin("guest", (s, input) -> {
            String[] a = parts(input, 4, 5);
            if (!a[1].equals("set")) throw new SkyProblem("errors.invalid");
            admin.target(s, a[0], island -> flag(s, island, "visitor", a, 2));
        });
        router.islandAdmin("member", (s, input) -> {
            String[] a = parts(input, 5, 6);
            if (!a[1].equals("set")) throw new SkyProblem("errors.invalid");
            admin.target(s, a[0], island -> playerFlag(s, island, a));
        });
    }

    private void template(CommandSender sender, String arg) {
        String[] a = parts(arg, 2, 6);
        admin.target(sender, a[0], island -> {
            switch (a[1]) {
                case "list" -> show(sender, island, d -> d.templates().entrySet().stream().map(e ->
                        e.getKey() + " (" + e.getValue().priority() + ")").sorted().toList().toString());
                case "create" -> create(sender, island, a);
                case "delete" -> delete(sender, island, a);
                case "assign" -> assign(sender, island, a);
                case "set" -> {
                    if (a.length < 5 || !PermissionTemplate.validId(a[2])) throw new SkyProblem("errors.invalid");
                    flag(sender, island, a[2], a, 3);
                }
                default -> throw new SkyProblem("errors.invalid");
            }
        });
    }

    private void create(CommandSender sender, Island island, String[] a) {
        if (a.length != 4) throw new SkyProblem("errors.invalid");
        int priority = PermissionCommands.parsePriority(a[3]);
        edit(sender, island, d -> PermissionCommands.createTemplate(d, a[2], priority, sky.config().limits().maxTemplates()));
    }

    private void delete(CommandSender sender, Island island, String[] a) {
        if (a.length != 3 || PermissionTemplate.reserved(a[2])) throw new SkyProblem("errors.reserved");
        admin.confirm(sender, island, "role delete " + a[2], user -> edit(user, island, d -> {
            d.requireTemplate(a[2]);
            d.deleteTemplate(a[2]);
        }));
    }

    private void assign(CommandSender sender, Island island, String[] a) {
        if (a.length != 4) throw new SkyProblem("errors.invalid");
        admin.confirm(sender, island, "role assign " + a[2] + " " + a[3], user ->
                cmd.done(user, sky.resolvePlayerId(a[2]).thenCompose(id -> admin.edit(user, island, Kind.TEAM, d ->
                        admin.ui.team.change("assign", new String[]{"assign", a[3]}, d.owner(), id, d))
                        .thenCompose(d -> admin.ui.team.finishChange("assign", id, d, true)))));
    }

    private void coop(CommandSender sender, String arg) {
        String[] a = parts(arg, 2, 4);
        admin.target(sender, a[0], island -> {
            if (a[1].equals("list")) {
                show(sender, island, d -> d.coops().entrySet().stream().map(e ->
                        sky.feedback.displayName(e.getKey()) + "=" + e.getValue().expires()).sorted().toList().toString());
                return;
            }
            if (a.length < 3) throw new SkyProblem("errors.invalid");
            String op = switch (a[1]) {
                case "add" -> "coop";
                case "remove" -> "uncoop";
                default -> throw new SkyProblem("errors.invalid");
            };
            String min = a.length == 4 ? Integer.toString(AdminCommands.parseInt(a[3])) : "30";
            cmd.done(sender, sky.resolvePlayerId(a[2]).thenCompose(id -> admin.edit(sender, island, Kind.TEAM, d ->
                    modifyGrant(sender, d, id, op, min)).thenCompose(d -> admin.ui.team.finishChange(op, id, d, false))));
        });
    }

    private void modifyGrant(CommandSender sender, IslandData d, UUID id, String op, String min) {
        admin.ui.team.change(op, new String[]{"", min + "m"}, d.owner(), id, d);
        if (op.equals("coop")) {
            var grant = d.coops().get(id);
            d.coops().put(id, new IslandData.Coop(grant.expires(), grant.logout(), grant.template(), actor(sender),
                    grant.grantedAt(), grant.revokeOwnerOffline(), grant.revokeTeamOffline()));
        }
    }

    private void playerFlag(CommandSender sender, Island island, String[] a) {
        admin.confirm(sender, island, "member set " + String.join(" ", Arrays.copyOfRange(a, 2, a.length)), user ->
                cmd.done(user, sky.resolvePlayerId(a[2]).thenCompose(id ->
                        admin.edit(user, island, Kind.SETTINGS, d -> setFlag(d, id.toString(), a, 3)))));
    }

    private void flag(CommandSender sender, Island island, String target, String[] a, int index) {
        String action = switch (target) {
            case "visitor" -> "guest set";
            case "rule" -> "setting";
            default -> "role set " + target;
        };
        String details = String.join(" ", Arrays.copyOfRange(a, index, a.length));
        admin.confirm(sender, island, action + " " + details, user -> edit(user, island, d -> setFlag(d, target, a, index)));
    }

    private void setFlag(IslandData data, String target, String[] a, int index) {
        String world = a.length > index + 2 ? sky.worldDirectory.requireCanonicalKey(a[index + 2]) : sky.primaryWorld();
        var flag = sky.flags.requireFlag(a[index]);
        var scope = PermissionScope.of(sky.flags, data, world, target);
        if (!sky.flags.policy(world).editable(scope.kind(), flag)) throw new SkyProblem("errors.flag-locked");
        scope.withFlag(flag, state(a[index + 1])).store(data);
    }

    static Value state(String raw) {
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "allow" -> Value.ALLOW;
            case "deny" -> Value.DENY;
            case "inherit" -> Value.INHERIT;
            default -> AdminCommands.toggle(raw) ? Value.ALLOW : Value.DENY;
        };
    }

    private void meta(CommandSender sender, String arg) {
        String[] a = arg.strip().split(" +", 4);
        if (a.length < 2) throw new SkyProblem("errors.invalid");
        admin.target(sender, a[0], island -> {
            if (a[1].equals("list")) {
                show(sender, island, d -> d.meta().keySet().toString());
                return;
            }
            if (a.length < 3) throw new SkyProblem("errors.invalid");
            String key = a[2];
            if (a[1].equals("get")) {
                show(sender, island, d -> d.meta().getOrDefault(key, "-"));
                return;
            }
            if (!editableMeta(key)) throw new SkyProblem("errors.invalid");
            if (a[1].equals("set") && a.length == 4) {
                String value = IslandSettingsCommands.checked(a[3], 300);
                edit(sender, island, d -> d.meta().put(key, value));
            } else if (a[1].equals("remove") && a.length == 3) edit(sender, island, d -> d.meta().remove(key));
            else throw new SkyProblem("errors.invalid");
        });
    }

    static boolean editableMeta(String key) {
        return key.matches("[a-z0-9._:-]{1,128}") && !INTERNAL.contains(key);
    }

    private void edit(CommandSender sender, Island island, Consumer<IslandData> edit) {
        cmd.done(sender, admin.edit(sender, island, Kind.SETTINGS, edit));
    }

    private void show(CommandSender sender, Island island, Function<IslandData, String> read) {
        admin.reply(sender, sky.repository().load(island.id()), d ->
                sky.message("admin-list", island.displayName(), Component.text(read.apply(d))));
    }
}
