package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.domain.TriStateBitSet;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Parsed world-scoped role template mutation plan (WORLD domain only; never mutates island-wide admin roles). */
record TemplateChange(String action, String role, String id, UUID island, String worldKey, long version) {
    /** Identifies one linked (world, role) binding referencing a template. */
    record WorldLink(String worldKey, String role) {}

    TemplateChange {
        if (worldKey.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
    }

    static TemplateChange parse(IslandData d, String worldKey, String[] args) {
        if (worldKey.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
        String action = args[0];
        int count = switch (action) {
            case "delete", "unlink" -> 2;
            case "save", "link", "copy" -> 3;
            default -> throw new SkyProblem("errors.invalid");
        };
        if (args.length != count) throw new SkyProblem("errors.invalid");
        if ("delete".equals(action)) {
            return new TemplateChange(action, "", d.id + "/" + PermissionActions.name(args[1]), d.id, worldKey, d.version);
        }
        var role = d.roles.get(args[1]);
        if (role == null) throw new SkyProblem("errors.unknown-role");
        String id = "unlink".equals(action) ? linkedTemplate(d, worldKey, args[1])
                : d.id + "/" + PermissionActions.name(args[2]);
        if (id == null) throw new SkyProblem("errors.template");
        return new TemplateChange(action, args[1], id, d.id, worldKey, d.version);
    }

    static @Nullable String linkedTemplate(IslandData d, String worldKey, String roleKey) {
        IslandData.WorldAccess wa = d.world(worldKey);
        if (wa == null) return null;
        IslandData.WorldRole wr = wa.roles.get(roleKey);
        return wr == null ? null : wr.template();
    }

    String name() { return id.substring(id.indexOf('/') + 1); }

    /** Collects every (world, role) binding referencing this template across all worlds of the island. */
    static List<WorldLink> linked(IslandData d, String id) {
        List<WorldLink> out = new ArrayList<>();
        d.worlds.forEach((wk, wa) -> wa.roles.forEach((roleKey, wr) -> {
            if (id.equals(wr.template())) out.add(new WorldLink(wk, roleKey));
        }));
        out.sort(Comparator.comparing(WorldLink::worldKey).thenComparing(WorldLink::role));
        return List.copyOf(out);
    }

    boolean changesLibrary() { return "save".equals(action) || "toggle".equals(action) || "delete".equals(action); }

    TriStateBitSet contents(IslandPermissions flags, IslandData d) {
        if ("toggle".equals(action)) return TemplateLibrary.cycleFlag(flags, worldKey, id, role);
        if ("save".equals(action)) {
            IslandData.WorldAccess wa = d.world(worldKey);
            IslandData.WorldRole wr = wa == null ? null : wa.roles.get(role);
            return wr == null ? TriStateBitSet.EMPTY : flags.materializeWorldRole(wr.bits(), wr.template());
        }
        if (!flags.hasTemplate(id)) throw new SkyProblem("errors.template");
        return flags.filterDomain(flags.template(id), FlagDomain.WORLD);
    }

    void apply(IslandPermissions flags, IslandData next, TriStateBitSet bits) {
        TriStateBitSet worldBits = flags.filterDomain(bits, FlagDomain.WORLD);
        switch (action) {
            case "save", "toggle" -> checkLinkedRoles(flags, next, worldBits);
            case "delete" -> detachAllWorlds(flags, next, id);
            case "unlink" -> detachRole(flags, next, worldKey, role);
            case "link", "copy" -> {
                var roles = next.ensureWorld(worldKey, flags).roles;
                var old = roles.get(role);
                if (old == null) throw new SkyProblem("errors.unknown-role");
                PermissionScope.checkChanges(flags, worldKey, TargetScope.ROLE, FlagDomain.WORLD,
                        flags.materializeWorldRole(old.bits(), old.template()), worldBits);
                roles.put(role, "link".equals(action) ? new IslandData.WorldRole(TriStateBitSet.EMPTY, id)
                        : new IslandData.WorldRole(worldBits, null));
            }
            default -> throw new SkyProblem("errors.invalid");
        }
    }

    private void checkLinkedRoles(IslandPermissions flags, IslandData data, TriStateBitSet replacement) {
        if (!flags.hasTemplate(id)) return;
        TriStateBitSet previous = flags.template(id);
        PermissionScope.checkChanges(flags, worldKey, TargetScope.ROLE, FlagDomain.WORLD, previous, replacement);
        for (WorldLink link : linked(data, id)) {
            var local = data.world(link.worldKey()).roles.get(link.role()).bits();
            PermissionScope.checkChanges(flags, link.worldKey(), TargetScope.ROLE, FlagDomain.WORLD,
                    flags.materializeWorldRole(local, id),
                    PermissionRegistryStore.overlay(flags.currentState().flags(), local, replacement));
        }
    }

    private static void detachRole(IslandPermissions flags, IslandData next, String worldKey, String role) {
        IslandData.WorldAccess wa = next.world(worldKey);
        if (wa == null) return;
        var wr = wa.roles.get(role);
        if (wr != null && wr.template() != null) {
            wa.roles.put(role, new IslandData.WorldRole(flags.materializeWorldRole(wr.bits(), wr.template()), null));
        }
    }

    private static void detachAllWorlds(IslandPermissions flags, IslandData next, String templateId) {
        for (var link : linked(next, templateId)) detachRole(flags, next, link.worldKey(), link.role());
    }

    CompletableFuture<IslandData> commit(SkyRuntime sky, UUID actor, IslandPermissions.LiveState policy) {
        return sky.repo.locked(island, () -> sky.repo.load(island).thenCompose(old -> {
            PermissionActions.validate(old, actor, version);
            PermissionActions.checkPolicy(sky, old, actor, policy, "templates");
            if ("save".equals(action) && !sky.flags.hasTemplate(id)
                    && sky.flags.templates(island).size() >= sky.config.limits().maxTemplates()) {
                throw new SkyProblem("errors.limit");
            }
            TriStateBitSet bits = contents(sky.flags, old);
            IslandData next = old.copy();
            apply(sky.flags, next, bits);
            if (!changesLibrary()) return sky.repo.save(old, next, actor, Kind.SETTINGS);
            return sky.repo.save(old, next, actor, Kind.SETTINGS, s -> persist(sky, s, bits),
                    () -> sky.flags.templateChanged(id, "delete".equals(action) ? null : bits));
        }));
    }

    private void persist(SkyRuntime sky, SqlSession s, TriStateBitSet bits) {
        String table = sky.storage().tables().templates;
        if ("delete".equals(action)) {
            s.update("DELETE FROM " + table + " WHERE id=?", p -> p.setString(1, id));
        } else if (sky.flags.hasTemplate(id)) {
            int rows = s.update("UPDATE " + table + " SET entries_bits=? WHERE id=?",
                    p -> p.setBytes(1, bits.encode()).setString(2, id));
            if (rows != 1) throw new SkyProblem("errors.template");
        } else {
            s.update("INSERT INTO " + table + "(id,scope,source,entries_bits) VALUES(?,?,?,?)",
                    p -> p.setString(1, id).setString(2, "ROLE").setString(3, island.toString()).setBytes(4, bits.encode()));
        }
    }
}
