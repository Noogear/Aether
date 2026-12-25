package com.aether.sky.app;

import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.domain.RoleLadder;
import com.aether.sky.domain.TriStateBitSet;
import com.aether.sky.domain.TriStateBitSet.Value;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;
import static com.aether.sky.domain.TriStateBitSet.Value.ALLOW;
import static com.aether.sky.domain.TriStateBitSet.Value.DENY;
import static com.aether.sky.domain.TriStateBitSet.Value.INHERIT;

final class PermissionActions {
    private static final Pattern NAME = Pattern.compile("[\\p{L}0-9_-]{1,24}");
    private static final Set<String> RESERVED_ROLES = Set.of("owner", "visitor", "rule", "member", "manager", "coop");

    /** One editor target with its own override vector and inherited layers. */
    record Scope(IslandPermissions flags, String target, boolean locked, TriStateBitSet personal,
                 TriStateBitSet role, TriStateBitSet template, @Nullable UUID member, String templateName) {
        record Result(boolean allowed, String source, String parent, String conflict) {}

        static Scope of(IslandPermissions flags, IslandData d, String target) {
            if ("rule".equals(target) || "visitor".equals(target)) {
                boolean visitor = "visitor".equals(target);
                return new Scope(flags, target, visitor && d.locked, EMPTY, visitor ? d.visitors : d.rules, EMPTY, null, "");
            }
            var role = d.roles.get(target);
            UUID id = null;
            TriStateBitSet overrides = EMPTY;
            if (role == null) {
                try {
                    id = UUID.fromString(target);
                } catch (IllegalArgumentException invalid) {
                    throw new SkyProblem("errors.unknown-role");
                }
                var member = d.members.get(id);
                if (member == null || d.owner.equals(id)) throw new SkyProblem("errors.member");
                overrides = member.bits();
                role = d.roles.get(member.role());
            }
            if (role == null) throw new SkyProblem("errors.unknown-role");
            String name = role.template();
            return new Scope(flags, target, false, overrides, role.bits(), flags.template(name), id,
                    name == null ? "" : name.substring(name.indexOf('/') + 1));
        }

        TriStateBitSet local() { return member == null ? role : personal; }

        Scope with(TriStateBitSet bits) {
            return new Scope(flags, target, locked, member == null ? personal : bits,
                    member == null ? bits : role, template, member, templateName);
        }

        void store(IslandData d) {
            if ("visitor".equals(target)) d.visitors = role;
            else if ("rule".equals(target)) d.rules = role;
            else if (member != null) d.members.put(member, new IslandData.Member(d.members.get(member).role(), personal));
            else {
                var old = d.roles.get(target);
                if (old == null) throw new SkyProblem("errors.unknown-role");
                d.roles.put(target, new IslandData.Role(old.priority(), role, old.template()));
            }
        }

        Result explain(String key) {
            int id = flags.id(key);
            if ("rule".equals(target)) return new Result(role.value(id) == ALLOW, "rule", "", "");
            if (locked) return new Result(false, "lock", "", "lock");
            String parent = flags.parent(key);
            int group = parent.isEmpty() ? TriStateBitSet.NO_PARENT : flags.id(parent);
            Value g = group == TriStateBitSet.NO_PARENT ? INHERIT : TriStateBitSet.resolve(group, personal, role, template);
            Value child = TriStateBitSet.resolve(id, personal, role, template);
            boolean inherited = g == DENY || (child == INHERIT && g != INHERIT);
            return new Result(TriStateBitSet.allows(child, g), source(inherited ? group : id),
                    inherited ? parent : "", g == DENY ? parent : "");
        }

        private String source(int id) {
            if (personal.value(id) != INHERIT) return "personal";
            if (role.value(id) != INHERIT) return "visitor".equals(target) ? "visitor" : "role";
            return template.value(id) == INHERIT ? "default" : "template";
        }

        String origin(SkyRuntime sky, Player p, Result result) {
            String src = sky.text(p, "access.from-" + result.source, templateName);
            return result.parent.isEmpty() ? src : sky.text(p, "access.parent", label(sky, p, result.parent), src);
        }

        static String label(SkyRuntime sky, Player p, String key) {
            String msgKey = "coop".equals(key) ? "access.manage-coop" : "permissions." + key.replace(':', '-');
            return sky.text(p, msgKey);
        }

        String title(SkyRuntime sky, Player p) {
            return member == null ? sky.roleName(p, target) : sky.team.playerName(member);
        }
    }

    private final SkyRuntime sky;
    private final SkyCommands cmd;
    private final TemplateLibrary library;
    final Cache<String, PermissionEditor.Draft> stash = Caffeine.newBuilder()
            .maximumSize(1024).expireAfterWrite(Duration.ofMinutes(5)).build();

    PermissionActions(SkyRuntime sky) {
        this.sky = sky;
        cmd = sky.commands;
        library = new TemplateLibrary(sky, this);
        sky.plugin.container().scope().onClose(stash::invalidateAll);
    }

    void install() {
        cmd.player("preset", this::preset);
        cmd.player("flag", this::flag);
        cmd.player("newrole", this::newRole);
        cmd.player("renamerole", this::renameRole);
        cmd.player("roleprio", this::rolePriority);
        cmd.player("delrole", this::deleteRole);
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
        if (version >= 0 && data.version != version) throw new SkyProblem("errors.stale");
    }

    static void checkLadder(RoleLadder.Violation violation) {
        if (violation == RoleLadder.Violation.HIERARCHY) throw new SkyProblem("errors.hierarchy");
        if (violation == RoleLadder.Violation.PRIORITY) throw new SkyProblem("errors.priority");
    }

    private void commit(Player p, UUID island, long version, Consumer<IslandData> action, @Nullable Runnable saved) {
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
        Scope scope = Scope.of(sky.flags, data, target);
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
        int priority;
        try {
            priority = Integer.parseInt(parts[1]);
        } catch (NumberFormatException invalid) {
            throw new SkyProblem("errors.priority");
        }
        checkLadder(RoleLadder.checkCustom(priority));
        commit(p, data.id, data.version, d -> {
            if (d.roles.size() >= sky.config.limits().maxRoles()) throw new SkyProblem("errors.limit");
            if (d.roles.putIfAbsent(key, new IslandData.Role(priority, TriStateBitSet.EMPTY, null)) != null) {
                throw new SkyProblem("errors.duplicate");
            }
        }, () -> sky.commands.run(p, "expert", key));
    }

    private void renameRole(Player p, String args) {
        var data = owner(p, "permissions");
        String[] parts = args.split(" ");
        if (parts.length != 2) throw new SkyProblem("errors.policy-name");
        String oldKey = name(parts[0]);
        String newKey = name(parts[1]);
        if (RESERVED_ROLES.contains(oldKey) || RESERVED_ROLES.contains(newKey)) throw new SkyProblem("errors.reserved");
        if (!data.roles.containsKey(oldKey)) throw new SkyProblem("errors.unknown-role");
        commit(p, data.id, -1L, d -> {
            var existing = d.roles.get(oldKey);
            if (existing == null) throw new SkyProblem("errors.unknown-role");
            if (d.roles.containsKey(newKey)) throw new SkyProblem("errors.duplicate");
            d.roles.remove(oldKey);
            d.roles.put(newKey, existing);
            d.members.replaceAll((id, m) -> m.role().equals(oldKey) ? new IslandData.Member(newKey, m.bits()) : m);
            d.coops.replaceAll((id, c) -> c.role().equals(oldKey) ? new IslandData.Coop(c.expires(), c.logout(), newKey) : c);
        }, () -> sky.commands.run(p, "expert", newKey));
    }

    private void rolePriority(Player p, String args) {
        var data = owner(p, "permissions");
        String[] parts = args.split(" ");
        if (parts.length != 2) throw new SkyProblem("errors.invalid");
        String key = name(parts[0]);
        if ("owner".equals(key) || "visitor".equals(key) || "rule".equals(key)) throw new SkyProblem("errors.reserved");
        if (!data.roles.containsKey(key)) throw new SkyProblem("errors.unknown-role");
        int priority;
        try {
            priority = Integer.parseInt(parts[1]);
        } catch (NumberFormatException invalid) {
            throw new SkyProblem("errors.priority");
        }
        checkLadder(RoleLadder.checkCustom(priority));
        commit(p, data.id, -1L, d -> {
            var existing = d.roles.get(key);
            if (existing == null) throw new SkyProblem("errors.unknown-role");
            d.roles.put(key, new IslandData.Role(priority, existing.bits(), existing.template()));
        }, null);
    }

    private void deleteRole(Player p, String raw) {
        var data = owner(p, "permissions");
        String role = name(raw.strip());
        if (RESERVED_ROLES.contains(role)) throw new SkyProblem("errors.reserved");
        if (!data.roles.containsKey(role)) throw new SkyProblem("errors.unknown-role");
        cmd.confirm(p, sky.text(p, "access.delete") + " · " + role, role, () ->
                commit(p, data.id, -1L, d -> {
                    d.roles.remove(role);
                    d.members.replaceAll((id, m) -> m.role().equals(role) ? new IslandData.Member("member", m.bits()) : m);
                    d.coops.replaceAll((id, c) -> c.role().equals(role) ? new IslandData.Coop(c.expires(), c.logout(), "coop") : c);
                }, null));
    }

    private void preset(Player p, String arg) {
        var data = owner(p, "permissions");
        var next = data.copy();
        sky.flags.preset(next, arg);
        String title = sky.text(p, "access.preset", sky.text(p, "access.preset-" + next.preset));
        String info = sky.text(p, "access.preset-info", sky.text(p, next.locked ? "menus.private" : "menus.public"),
                difference(p, Scope.of(sky.flags, data, "visitor"), Scope.of(sky.flags, next, "visitor")),
                difference(p, Scope.of(sky.flags, data, "rule"), Scope.of(sky.flags, next, "rule")));
        cmd.review(p, data.id, title, info, actor -> commit(actor, data.id, data.version, d -> sky.flags.preset(d, arg), null));
    }

    private void flag(Player p, String args) {
        var data = owner(p, "permissions");
        String[] parts = args.split(" ");
        if (parts.length != 3) throw new SkyProblem("errors.invalid");
        Value state;
        try {
            state = Value.valueOf(parts[2].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new SkyProblem("errors.invalid");
        }
        Scope scope = Scope.of(sky.flags, data, parts[0]);
        String key = parts[1];
        if (!sky.flags.editable(scope.target(), key)) throw new SkyProblem("errors.invalid");
        Scope after = scope.with(scope.local().with(sky.flags.id(key), state));
        boolean sensitive = sky.flags.restricted(key) || sky.flags.parent(key).isEmpty()
                || "permissions".equals(key) || "templates".equals(key) || "rule".equals(scope.target());
        if (sensitive) review(p, data, scope, after, null);
        else commit(p, data.id, data.version, after::store, null);
    }

    void review(Player p, IslandData data, Scope before, Scope after, @Nullable Runnable saved) {
        requireOwner(data, p.getUniqueId());
        String title = sky.text(p, "access.apply", before.title(sky, p));
        String info = sky.text(p, "access.change-info", difference(p, before, after));
        TriStateBitSet expectedLocal = before.local();
        cmd.review(p, data.id, title, info, actor -> commit(actor, data.id, -1L, next -> {
            Scope current = Scope.of(sky.flags, next, before.target());
            if (!current.local().equals(expectedLocal)) throw new SkyProblem("errors.stale");
            after.store(next);
        }, saved));
    }

    String difference(Player p, Scope before, Scope after) {
        List<String> changes = new ArrayList<>();
        for (String key : sky.flags.keys()) {
            if (!sky.flags.editable(before.target(), key)) continue;
            int id = sky.flags.id(key);
            boolean changed = before.local().value(id) != after.local().value(id);
            boolean allowed = after.explain(key).allowed();
            if (!changed && before.explain(key).allowed() == allowed) continue;
            String state = sky.text(p, "permissions." + after.local().value(id).name());
            changes.add(sky.text(p, "access.diff", Scope.label(sky, p, key), state, sky.text(p, allowed ? "yes" : "no")));
        }
        return join(p, changes);
    }

    String join(Player p, List<String> names) {
        return names.isEmpty() ? sky.text(p, "access.none") : String.join(sky.text(p, "divider"), names);
    }
}
