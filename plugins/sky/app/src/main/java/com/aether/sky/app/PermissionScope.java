package com.aether.sky.app;

import com.aether.sky.api.SkyProblem;
import com.aether.sky.domain.TriStateBitSet;
import com.aether.sky.domain.TriStateBitSet.Value;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;
import static com.aether.sky.domain.TriStateBitSet.Value.*;

/** One editor target with its own override vector and the layers it inherits from. */
record PermissionScope(IslandPermissions flags, String target, boolean locked, TriStateBitSet personal,
                       TriStateBitSet role, TriStateBitSet template, @Nullable UUID member, String templateName) {
    record Result(boolean allowed, String source, String parent, String conflict) {}

    static PermissionScope of(IslandPermissions flags, IslandData d, String target) {
        if (target.equals("rule") || target.equals("visitor")) {
            boolean visitor = target.equals("visitor");
            return new PermissionScope(flags, target, visitor && d.locked, EMPTY, visitor ? d.visitors : d.rules, EMPTY, null, "");
        }
        var role = d.roles.get(target);
        UUID id = null;
        var overrides = EMPTY;
        if (role == null) {
            id = UUID.fromString(target);
            var member = d.members.get(id);
            if (member == null || d.owner.equals(id)) throw new SkyProblem("errors.member");
            overrides = member.bits();
            role = d.roles.get(member.role());
        }
        if (role == null) throw new SkyProblem("errors.unknown-role");
        String name = role.template();
        return new PermissionScope(flags, target, false, overrides, role.bits(), flags.template(name), id,
                name == null ? "" : name.substring(name.indexOf('/') + 1));
    }

    TriStateBitSet local() { return member == null ? role : personal; }

    PermissionScope with(TriStateBitSet bits) {
        return new PermissionScope(flags, target, locked, member == null ? personal : bits,
                member == null ? bits : role, template, member, templateName);
    }

    void store(IslandData d) {
        if (target.equals("visitor")) d.visitors = role;
        else if (target.equals("rule")) d.rules = role;
        else if (member != null) d.members.put(member, new IslandData.Member(d.members.get(member).role(), personal));
        else {
            var old = d.roles.get(target);
            d.roles.put(target, new IslandData.Role(old.priority(), role, old.template()));
        }
    }

    Result explain(String key) {
        int id = flags.id(key);
        if (target.equals("rule")) return new Result(role.value(id) == ALLOW, "rule", "", "");
        if (locked) return new Result(false, "lock", "", "lock");
        String parent = flags.parent(key);
        int group = parent.isEmpty() ? -1 : flags.id(parent);
        Value g = TriStateBitSet.resolve(group, personal, role, template);
        Value child = TriStateBitSet.resolve(id, personal, role, template);
        boolean inherited = g == DENY || child == INHERIT && g != INHERIT;
        return new Result(TriStateBitSet.allows(child, g), source(inherited ? group : id),
                inherited ? parent : "", g == DENY ? parent : "");
    }

    private String source(int id) {
        if (personal.value(id) != INHERIT) return "personal";
        if (role.value(id) != INHERIT) return target.equals("visitor") ? "visitor" : "role";
        return template.value(id) == INHERIT ? "default" : "template";
    }

    String origin(SkyRuntime sky, Player p, Result result) {
        String source = sky.text(p, "access.from-" + result.source, templateName);
        if (result.parent.isEmpty()) return source;
        return sky.text(p, "access.parent", label(sky, p, result.parent), source);
    }

    static String label(SkyRuntime sky, Player p, String key) {
        return sky.text(p, key.equals("coop") ? "access.manage-coop" : "permissions." + key.replace(':', '-'));
    }

    String title(SkyRuntime sky, Player p) {
        return member == null ? sky.roleName(p, target) : sky.team.playerName(member);
    }
}
