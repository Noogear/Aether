package com.aether.sky.app;

import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.domain.TriStateBitSet;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class TemplateLibrary {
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
        String[] parts = args.split(" ");
        int required = switch (parts[0]) {
            case "for", "show", "name" -> 2;
            case "use" -> 3;
            case "choose" -> parts.length == 1 ? 1 : 2;
            default -> 0;
        };
        if (required > 0 && parts.length != required) throw new SkyProblem("errors.invalid");
        switch (parts[0]) {
            case "for" -> library(p, data, role(data, parts[1]));
            case "show" -> show(p, data, PermissionActions.name(parts[1]));
            case "choose" -> choose(p, data, parts.length > 1 ? PermissionActions.name(parts[1]) : "");
            case "use" -> use(p, data, role(data, parts[1]), PermissionActions.name(parts[2]));
            default -> {
                PermissionActions.requireOwner(data, p.getUniqueId());
                if (parts[0].equals("name")) sky.menus.open(p, "template-name", Map.of("role", role(data, parts[1])));
                else review(p, data, TemplateChange.parse(data, parts));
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
        });
    }

    void roles(Player p, IslandData data) {
        list(p, data, sky.text(p, "menus.role"), "permissions", d -> {
            var entries = new ArrayList<Entry>();
            boolean owner = d.owner.equals(p.getUniqueId());
            if (owner) entries.add(Entry.extension(SkyMenus.icon(Material.WRITABLE_BOOK, sky.text(p, "access.new-role"),
                    sky.text(p, "access.name-limit")), c -> sky.commands.run(p, "newrole", "")));
            for (String key : d.roles.keySet().stream().sorted().toList()) {
                String lore = sky.text(p, owner ? "access.role-tools" : "access.view-role", binding(p, d, key));
                entries.add(Entry.extension(SkyMenus.icon(Material.BOOK, sky.roleName(p, key), lore), c -> {
                    if (owner && c.action() == MenuClick.Action.RIGHT) sky.commands.run(p, "template", "for " + key);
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
        list(p, data, name, "templates", d -> {
            List<Entry> entries = new ArrayList<>();
            if (!sky.flags.hasTemplate(id)) return entries;
            if (d.owner.equals(p.getUniqueId())) {
                entries.add(entry(p, Material.BOOKSHELF, sky.text(p, "access.choose"), references(p, d, id), "choose " + name));
                entries.add(entry(p, Material.LAVA_BUCKET, sky.text(p, "access.delete"), sky.text(p, "access.delete-hint"), "delete " + name));
            }
            var bits = sky.flags.template(id);
            for (String key : sky.flags.keys()) {
                var value = bits.value(sky.flags.id(key));
                if (value == TriStateBitSet.Value.INHERIT) continue;
                var icon = value == TriStateBitSet.Value.ALLOW ? Material.LIME_DYE : Material.RED_DYE;
                entries.add(Entry.extension(SkyMenus.icon(icon, PermissionScope.label(sky, p, key),
                        sky.text(p, "permissions." + value.name())), c -> {}));
            }
            return entries;
        });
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

    private void review(Player p, IslandData d, TemplateChange plan) {
        var bits = plan.contents(sky.flags, d);
        String action = plan.action();
        if (action.equals("save") && !sky.flags.hasTemplate(plan.id())) {
            sky.commands.done(p, plan.commit(sky, p.getUniqueId()));
            return;
        }
        String subject = plan.role().isEmpty() ? plan.name() : sky.text(p, "access.use", sky.roleName(p, plan.role()), plan.name());
        String title = sky.text(p, "access.operation", sky.text(p, "access." + action), subject);
        String info = sky.text(p, "access.impact", sky.text(p, "access." + action + "-hint"),
                references(p, d, plan.id()), diff(p, d, plan, bits));
        sky.commands.review(p, d.id, title, info, actor -> sky.commands.done(actor, plan.commit(sky, actor.getUniqueId())));
    }

    private String diff(Player p, IslandData d, TemplateChange plan, TriStateBitSet bits) {
        var next = d.copy();
        plan.apply(sky.flags, next, bits);
        List<String> lines = new ArrayList<>();
        if (plan.action().equals("save")) {
            var old = new PermissionScope(sky.flags, plan.role(), false, TriStateBitSet.EMPTY,
                    sky.flags.template(plan.id()), TriStateBitSet.EMPTY, null, "");
            lines.add(actions.difference(p, old, old.with(bits)));
            for (String key : plan.linked(d)) {
                var before = PermissionScope.of(sky.flags, d, key);
                var after = new PermissionScope(sky.flags, key, false, before.personal(), before.role(), bits, null, plan.name());
                lines.add(sky.text(p, "access.role-impact", sky.roleName(p, key), actions.difference(p, before, after)));
            }
        } else if (!plan.action().equals("delete")) {
            var before = PermissionScope.of(sky.flags, d, plan.role());
            var after = PermissionScope.of(sky.flags, next, plan.role());
            lines.add(actions.difference(p, before, after));
        }
        return actions.join(p, lines);
    }
}
