package com.aether.sky.app;

import com.aether.sky.api.SkyChangeEvent.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.domain.RoleLadder;
import com.aether.sky.domain.TriStateBitSet;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

final class PermissionActions {
    private static final Pattern NAME = Pattern.compile("[\\p{L}0-9_-]{1,24}");
    private final SkyRuntime sky;
    private final SkyCommands cmd;
    private final TemplateLibrary library;

    PermissionActions(SkyRuntime sky) {
        this.sky = sky;
        cmd = sky.commands;
        library = new TemplateLibrary(sky, this);
    }

    void install() {
        cmd.player("preset", this::preset);
        cmd.player("flag", this::flag);
        cmd.player("newrole", this::newRole);
        cmd.player("template", library::command);
        cmd.player("expert", this::expert);
    }

    static String name(String raw) {
        if (!NAME.matcher(raw).matches()) throw new SkyProblem("errors.policy-name");
        return raw;
    }

    IslandData owner(Player p, String permission) {
        var data = cmd.require(p, permission);
        requireOwner(data, p.getUniqueId());
        return data;
    }

    static void requireOwner(IslandData data, UUID actor) {
        if (!data.owner.equals(actor)) throw new SkyProblem("errors.permissions");
    }

    static void validate(IslandData data, UUID actor, long version) {
        requireOwner(data, actor);
        if (data.version != version) throw new SkyProblem("errors.stale");
    }

    private void commit(Player p, UUID island, long version, Consumer<IslandData> action) {
        commit(p, island, version, action, null);
    }

    private void commit(Player p, UUID island, long version, Consumer<IslandData> action, @org.jspecify.annotations.Nullable Runnable saved) {
        UUID actor = p.getUniqueId();
        var write = sky.repo.edit(island, actor, Kind.SETTINGS, next -> {
            validate(next, actor, version);
            action.accept(next);
        });
        if (saved != null) write.thenRun(() -> sky.plugin.scheduler().runOnEntity(p, saved, null));
        cmd.done(p, write);
    }

    private void expert(Player p, String target) {
        var data = cmd.require(p, "permissions");
        if (target.isBlank()) {
            library.roles(p, data);
            return;
        }
        var scope = PermissionScope.of(sky.flags, data, target);
        new PermissionEditor(sky, this, p, data.id, scope.target()).open(scope);
    }

    private void newRole(Player p, String args) {
        var data = owner(p, "permissions");
        if (args.isBlank()) {
            sky.menus.open(p, "create-role");
            return;
        }
        String[] parts = args.split(" ");
        if (parts.length != 2) throw new SkyProblem("errors.policy-name");
        String key = name(parts[0]);
        if (Set.of("owner", "visitor", "rule").contains(key)) throw new SkyProblem("errors.reserved");
        int priority = Integer.parseInt(parts[1]);
        RoleLadder.requireCustom(priority);
        commit(p, data.id, data.version, d -> {
            var role = new IslandData.Role(priority, TriStateBitSet.EMPTY, null);
            if (d.roles.putIfAbsent(key, role) != null) throw new SkyProblem("errors.duplicate");
        });
    }

    private void preset(Player p, String arg) {
        var data = owner(p, "permissions");
        var next = data.copy();
        sky.flags.preset(next, arg);
        String title = sky.text(p, "access.preset", sky.text(p, "access.preset-" + next.preset));
        String info = sky.text(p, "access.preset-info", sky.text(p, next.locked ? "menus.private" : "menus.public"),
                difference(p, PermissionScope.of(sky.flags, data, "visitor"), PermissionScope.of(sky.flags, next, "visitor")),
                difference(p, PermissionScope.of(sky.flags, data, "rule"), PermissionScope.of(sky.flags, next, "rule")));
        cmd.review(p, data.id, title, info, actor -> commit(actor, data.id, data.version, d -> sky.flags.preset(d, arg)));
    }

    private void flag(Player p, String args) {
        var data = owner(p, "permissions");
        String[] parts = args.split(" ");
        if (parts.length != 3) throw new SkyProblem("errors.invalid");
        var state = TriStateBitSet.Value.valueOf(parts[2].toUpperCase(Locale.ROOT));
        var scope = PermissionScope.of(sky.flags, data, parts[0]);
        String key = parts[1];
        if (!sky.flags.editable(scope.target(), key)) throw new SkyProblem("errors.invalid");
        var after = scope.with(scope.local().with(sky.flags.id(key), state));
        boolean sensitive = sky.flags.restricted(key) || sky.flags.parent(key).isEmpty()
                || key.equals("permissions") || key.equals("templates") || scope.target().equals("rule");
        if (sensitive) review(p, data, scope, after, null);
        else commit(p, data.id, data.version, after::store);
    }

    void review(Player p, IslandData data, PermissionScope before, PermissionScope after,
                @org.jspecify.annotations.Nullable Runnable saved) {
        requireOwner(data, p.getUniqueId());
        String title = sky.text(p, "access.apply", before.title(sky, p));
        String info = sky.text(p, "access.change-info", difference(p, before, after));
        cmd.review(p, data.id, title, info, actor -> commit(actor, data.id, data.version, after::store, saved));
    }

    String difference(Player p, PermissionScope before, PermissionScope after) {
        List<String> changes = new ArrayList<>();
        for (String key : sky.flags.keys()) {
            if (!sky.flags.editable(before.target(), key)) continue;
            int id = sky.flags.id(key);
            boolean changed = before.local().value(id) != after.local().value(id);
            boolean allowed = after.explain(key).allowed();
            if (!changed && before.explain(key).allowed() == allowed) continue;
            String state = sky.text(p, "permissions." + after.local().value(id).name());
            changes.add(sky.text(p, "access.diff", PermissionScope.label(sky, p, key), state, sky.text(p, allowed ? "yes" : "no")));
        }
        return join(p, changes);
    }

    String join(Player p, List<String> names) {
        return names.isEmpty() ? sky.text(p, "access.none") : String.join(sky.text(p, "divider"), names);
    }
}
