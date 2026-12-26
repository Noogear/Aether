package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.PermissionActions.Scope;
import com.aether.sky.domain.TriStateBitSet;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

final class TemplateLibrary {
    private static final Set<String> BUILTIN_ROLES = Set.of("member", "manager", "coop");

    record Change(String action, String role, String id, UUID island, long version) {
        static Change parse(IslandData d, String[] args) {
            String action = args[0];
            int count = switch (action) {
                case "delete", "unlink" -> 2;
                case "save", "link", "copy" -> 3;
                default -> throw new SkyProblem("errors.invalid");
            };
            if (args.length != count) throw new SkyProblem("errors.invalid");
            if ("delete".equals(action)) {
                return new Change(action, "", d.id + "/" + PermissionActions.name(args[1]), d.id, d.version);
            }
            var role = d.roles.get(args[1]);
            if (role == null) throw new SkyProblem("errors.unknown-role");
            String id = "unlink".equals(action) ? role.template() : d.id + "/" + PermissionActions.name(args[2]);
            if (id == null) throw new SkyProblem("errors.template");
            return new Change(action, args[1], id, d.id, d.version);
        }

        String name() { return id.substring(id.indexOf('/') + 1); }

        List<String> linked(IslandData d) {
            return d.roles.keySet().stream().filter(key -> id.equals(d.roles.get(key).template())).sorted().toList();
        }

        boolean changesLibrary() { return "save".equals(action) || "delete".equals(action); }

        TriStateBitSet contents(IslandPermissions flags, IslandData d) {
            if ("save".equals(action)) return flags.materialize(d.roles.get(role));
            if (!flags.hasTemplate(id)) throw new SkyProblem("errors.template");
            return flags.template(id);
        }

        void apply(IslandPermissions flags, IslandData next, TriStateBitSet bits) {
            switch (action) {
                case "save" -> { }
                case "delete" -> linked(next).forEach(key -> detach(flags, next, key));
                case "unlink" -> detach(flags, next, role);
                case "link" -> next.roles.put(role, new IslandData.Role(next.roles.get(role).priority(), TriStateBitSet.EMPTY, id));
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
                PermissionActions.validate(old, actor, -1L);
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
                s.update("UPDATE " + table + " SET entries_bits=? WHERE id=?", p -> p.setBytes(1, bits.encode()).setString(2, id));
            } else {
                s.update("INSERT INTO " + table + "(id,scope,source,entries_bits) VALUES(?,?,?,?)",
                        p -> p.setString(1, id).setString(2, "ROLE").setString(3, island.toString()).setBytes(4, bits.encode()));
            }
        }
    }

    private final SkyRuntime sky;
    private final PermissionActions actions;

    TemplateLibrary(SkyRuntime sky, PermissionActions actions) {
        this.sky = sky;
        this.actions = actions;
    }

    void command(Player p, String args) {
        var data = sky.commands.require(p, "templates");
        if (args.isBlank()) {
            library(p, data, "");
            return;
        }
        String[] parts = args.split(" +");
        switch (parts[0]) {
            case "for" -> {
                if (parts.length < 2) throw new SkyProblem("errors.invalid");
                library(p, data, role(data, parts[1]));
            }
            case "show" -> {
                if (parts.length < 2) throw new SkyProblem("errors.invalid");
                show(p, data, PermissionActions.name(parts[1]));
            }
            case "choose" -> choose(p, data, parts.length > 1 ? PermissionActions.name(parts[1]) : "");
            case "use" -> {
                if (parts.length < 3) throw new SkyProblem("errors.invalid");
                use(p, data, role(data, parts[1]), PermissionActions.name(parts[2]));
            }
            default -> {
                PermissionActions.requireOwner(data, p.getUniqueId());
                if ("name".equals(parts[0])) {
                    if (parts.length < 2) throw new SkyProblem("errors.invalid");
                    sky.menus.open(p, "template-name", Map.of("role", role(data, parts[1])));
                } else {
                    review(p, data, Change.parse(data, parts));
                }
            }
        }
    }

    private String role(IslandData data, String name) {
        if (!data.roles.containsKey(name)) throw new SkyProblem("errors.unknown-role");
        return name;
    }

    private void list(Player p, IslandData data, String title, String permission, Function<IslandData, List<Entry>> content) {
        sky.menus.liveList(p, title, () -> {
            var current = sky.repo.cached(data.id);
            if (current == null || !current.members.containsKey(p.getUniqueId())
                    || !sky.flags.allowed(current, p.getUniqueId(), permission)) return List.of();
            return content.apply(current);
        }, data.id);
    }

    void roles(Player p, IslandData data) {
        list(p, data, sky.text(p, "menus.role"), "permissions", d -> {
            var entries = new ArrayList<Entry>();
            boolean owner = d.owner.equals(p.getUniqueId());
            if (owner) {
                entries.add(Entry.extension(SkyMenus.icon(Material.WRITABLE_BOOK, sky.text(p, "access.new-role"),
                        sky.text(p, "access.name-limit")), c -> sky.commands.run(p, "newrole", "")));
            }
            for (String key : d.roles.keySet().stream().sorted().toList()) {
                String lore = sky.text(p, owner ? "access.role-tools" : "access.view-role", binding(p, d, key));
                entries.add(Entry.extension(SkyMenus.icon(Material.BOOK, sky.roleName(p, key), lore), c -> {
                    if (owner && c.isShiftClick() && !BUILTIN_ROLES.contains(key)) sky.commands.run(p, "delrole", key);
                    else if (owner && c.action() == MenuClick.Action.RIGHT) sky.commands.run(p, "template", "for " + key);
                    else sky.commands.run(p, "expert", key);
                }));
            }
            return entries;
        });
    }

    private String binding(Player p, IslandData data, String role) {
        String id = data.roles.get(role).template();
        return id == null ? sky.text(p, "access.independent") : sky.text(p, "access.bound", id.substring(id.indexOf('/') + 1));
    }

    private Entry entry(Player p, Material icon, String title, String hint, String args) {
        return Entry.extension(SkyMenus.icon(icon, title, hint), c -> sky.commands.run(p, "template", args));
    }

    private void library(Player p, IslandData data, String role) {
        String title = role.isEmpty() ? sky.text(p, "access.library") : sky.text(p, "access.for", sky.roleName(p, role));
        list(p, data, title, "templates", d -> {
            List<Entry> items = new ArrayList<>();
            boolean owner = d.owner.equals(p.getUniqueId());
            if (owner) {
                String create = role.isEmpty() ? "choose" : "name " + role;
                items.add(entry(p, Material.WRITABLE_BOOK, sky.text(p, "access.new"), sky.text(p, "access.save-hint"), create));
                if (!role.isEmpty() && d.roles.get(role).template() != null) {
                    items.add(entry(p, Material.SHEARS, sky.text(p, "access.unlink"), binding(p, d, role), "unlink " + role));
                }
            }
            for (String key : sky.flags.templates(d.id)) {
                String name = key.substring(key.indexOf('/') + 1);
                String open = !owner || role.isBlank() ? "show " + name : "use " + role + " " + name;
                items.add(entry(p, Material.ENCHANTED_BOOK, name, references(p, d, key), open));
            }
            return items;
        });
    }

    private String references(Player p, IslandData d, String id) {
        var linked = d.roles.entrySet().stream().filter(e -> id.equals(e.getValue().template()))
                .map(e -> sky.roleName(p, e.getKey())).sorted().toList();
        return sky.text(p, "access.references", linked.size(), actions.join(p, linked));
    }

    private void choose(Player p, IslandData data, String name) {
        PermissionActions.requireOwner(data, p.getUniqueId());
        list(p, data, sky.text(p, "access.choose"), "templates", d -> d.roles.keySet().stream().sorted()
                .map(role -> entry(p, Material.BOOK, sky.roleName(p, role), binding(p, d, role),
                        name.isEmpty() ? "name " + role : "use " + role + " " + name)).toList());
    }

    private void show(Player p, IslandData data, String name) {
        String id = data.id + "/" + name;
        if (!sky.flags.hasTemplate(id)) throw new SkyProblem("errors.template");
        list(p, data, name, "templates", d -> templateEntries(p, d, name, id));
    }

    private List<Entry> templateEntries(Player p, IslandData d, String name, String id) {
        List<Entry> entries = new ArrayList<>();
        if (!sky.flags.hasTemplate(id)) return entries;
        boolean isOwner = d.owner.equals(p.getUniqueId());
        if (isOwner) {
            entries.add(entry(p, Material.BOOKSHELF, sky.text(p, "access.choose"), references(p, d, id), "choose " + name));
            entries.add(entry(p, Material.LAVA_BUCKET, sky.text(p, "access.delete"), sky.text(p, "access.delete-hint"), "delete " + name));
        }
        var bits = sky.flags.template(id);
        for (String key : sky.flags.keys()) {
            var value = bits.value(sky.flags.id(key));
            if (value == TriStateBitSet.Value.INHERIT && !isOwner) continue;
            if (!sky.flags.editable("member", key)) continue;
            entries.add(Entry.extension(SkyMenus.icon(flagIcon(value), Scope.label(sky, p, key),
                    sky.text(p, "permissions." + value.name())), c -> {
                if (isOwner) toggleTemplateFlag(p, d, id, key, value);
            }));
        }
        return entries;
    }

    private static Material flagIcon(TriStateBitSet.Value value) {
        return switch (value) {
            case ALLOW -> Material.LIME_DYE;
            case DENY -> Material.RED_DYE;
            case INHERIT -> Material.GRAY_DYE;
        };
    }

    private void toggleTemplateFlag(Player p, IslandData d, String id, String key, TriStateBitSet.Value current) {
        TriStateBitSet.Value nextVal = switch (current) {
            case INHERIT -> TriStateBitSet.Value.ALLOW;
            case ALLOW -> TriStateBitSet.Value.DENY;
            case DENY -> TriStateBitSet.Value.INHERIT;
        };
        TriStateBitSet nextBits = sky.flags.template(id).with(sky.flags.id(key), nextVal);
        sky.db().writeVoidAsync(s -> s.update("UPDATE " + sky.storage().tables().templates + " SET entries_bits=? WHERE id=?",
                ps -> ps.setBytes(1, nextBits.encode()).setString(2, id)))
                .thenRun(() -> {
                    sky.flags.templateChanged(id, nextBits);
                    sky.changed(d.view(), Kind.SETTINGS, p.getUniqueId());
                }).exceptionally(ex -> sky.commands.failure(p, ex));
    }

    private void use(Player p, IslandData data, String role, String name) {
        PermissionActions.requireOwner(data, p.getUniqueId());
        if (!sky.flags.hasTemplate(data.id + "/" + name)) throw new SkyProblem("errors.template");
        String title = sky.text(p, "access.use", sky.roleName(p, role), name);
        String args = role + " " + name;
        sky.menus.list(p, title, List.of(
                entry(p, Material.CHAINMAIL_CHESTPLATE, sky.text(p, "access.link"), sky.text(p, "access.link-hint"), "link " + args),
                entry(p, Material.PAPER, sky.text(p, "access.copy"), sky.text(p, "access.copy-hint"), "copy " + args),
                entry(p, Material.WRITABLE_BOOK, sky.text(p, "access.save"), sky.text(p, "access.save-hint"), "save " + args),
                entry(p, Material.BOOK, name, references(p, data, data.id + "/" + name), "show " + name)));
    }

    private void review(Player p, IslandData d, Change plan) {
        var bits = plan.contents(sky.flags, d);
        String action = plan.action();
        if ("save".equals(action) && !sky.flags.hasTemplate(plan.id())) {
            sky.commands.done(p, plan.commit(sky, p.getUniqueId()));
            return;
        }
        String subject = plan.role().isEmpty() ? plan.name() : sky.text(p, "access.use", sky.roleName(p, plan.role()), plan.name());
        String title = sky.text(p, "access.operation", sky.text(p, "access." + action), subject);
        String info = sky.text(p, "access.impact", sky.text(p, "access." + action + "-hint"),
                references(p, d, plan.id()), diff(p, d, plan, bits));
        sky.commands.review(p, d.id, title, info, actor -> sky.commands.done(actor, plan.commit(sky, actor.getUniqueId())));
    }

    private String diff(Player p, IslandData d, Change plan, TriStateBitSet bits) {
        var next = d.copy();
        plan.apply(sky.flags, next, bits);
        List<String> lines = new ArrayList<>();
        if ("save".equals(plan.action())) {
            var old = new Scope(sky.flags, plan.role(), false, TriStateBitSet.EMPTY,
                    sky.flags.template(plan.id()), TriStateBitSet.EMPTY, null, "");
            lines.add(actions.difference(p, old, old.with(bits)));
            for (String key : plan.linked(d)) {
                var before = Scope.of(sky.flags, d, key);
                var after = new Scope(sky.flags, key, false, before.personal(), before.role(), bits, null, plan.name());
                lines.add(sky.text(p, "access.role-impact", sky.roleName(p, key), actions.difference(p, before, after)));
            }
        } else if (!"delete".equals(plan.action())) {
            var before = Scope.of(sky.flags, d, plan.role());
            var after = Scope.of(sky.flags, next, plan.role());
            lines.add(actions.difference(p, before, after));
        }
        return actions.join(p, lines);
    }
}
