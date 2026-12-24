package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.sky.api.SkyChangeEvent.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.domain.TriStateBitSet;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Version-bound template operation. Previews and commits use the same role transformations. */
record TemplateChange(String action, String role, String id, UUID island, long version) {
    static TemplateChange parse(IslandData d, String[] args) {
        String action = args[0];
        int count = switch (action) {
            case "delete", "unlink" -> 2;
            case "save", "link", "copy" -> 3;
            default -> throw new SkyProblem("errors.invalid");
        };
        if (args.length != count) throw new SkyProblem("errors.invalid");
        if (action.equals("delete")) {
            return new TemplateChange(action, "", d.id + "/" + PermissionActions.name(args[1]), d.id, d.version);
        }
        var role = d.roles.get(args[1]);
        if (role == null) throw new SkyProblem("errors.unknown-role");
        String id = action.equals("unlink") ? role.template() : d.id + "/" + PermissionActions.name(args[2]);
        if (id == null) throw new SkyProblem("errors.template");
        return new TemplateChange(action, args[1], id, d.id, d.version);
    }

    String name() { return id.substring(id.indexOf('/') + 1); }

    List<String> linked(IslandData d) {
        return d.roles.keySet().stream().filter(key -> id.equals(d.roles.get(key).template())).sorted().toList();
    }

    private boolean changesLibrary() { return action.equals("save") || action.equals("delete"); }

    TriStateBitSet contents(IslandPermissions flags, IslandData d) {
        if (action.equals("save")) return flags.materialize(d.roles.get(role));
        if (!flags.hasTemplate(id)) throw new SkyProblem("errors.template");
        return flags.template(id);
    }

    void apply(IslandPermissions flags, IslandData next, TriStateBitSet bits) {
        switch (action) {
            case "save" -> { }
            case "delete" -> linked(next).forEach(key -> detach(flags, next, key));
            case "unlink" -> detach(flags, next, role);
            case "link" -> next.roles.put(role, new IslandData.Role(next.roles.get(role).priority(),
                    TriStateBitSet.EMPTY, id));
            case "copy" -> next.roles.put(role, new IslandData.Role(next.roles.get(role).priority(), bits, null));
            default -> throw new SkyProblem("errors.invalid");
        }
    }

    private static void detach(IslandPermissions flags, IslandData next, String role) {
        var source = next.roles.get(role);
        next.roles.put(role, new IslandData.Role(source.priority(), flags.materialize(source), null));
    }

    CompletableFuture<IslandData> commit(SkyRuntime sky, UUID actor) {
        return sky.repo.locked(island, () -> sky.repo.load(island).thenCompose(old -> {
            PermissionActions.validate(old, actor, version);
            var bits = contents(sky.flags, old);
            var next = old.copy();
            apply(sky.flags, next, bits);
            if (!changesLibrary()) return sky.repo.save(old, next, actor, Kind.SETTINGS);
            return sky.repo.save(old, next, actor, Kind.SETTINGS, s -> persist(sky, s, bits),
                    () -> sky.flags.templateChanged(id, action.equals("delete") ? null : bits));
        }));
    }

    private void persist(SkyRuntime sky, SqlSession s, TriStateBitSet bits) {
        String table = sky.tables.templates;
        if (action.equals("delete")) {
            s.update("DELETE FROM " + table + " WHERE id=?", p -> p.setString(1, id));
        } else if (sky.flags.hasTemplate(id)) {
            s.update("UPDATE " + table + " SET entries_bits=? WHERE id=?", p -> p.setBytes(1, bits.encode()).setString(2, id));
        } else {
            s.update("INSERT INTO " + table + "(id,scope,source,entries_bits) VALUES(?,?,?,?)",
                    p -> p.setString(1, id).setString(2, "ROLE").setString(3, island.toString()).setBytes(4, bits.encode()));
        }
    }
}
