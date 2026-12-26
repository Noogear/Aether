package com.aether.sky.app;

import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.PermissionActions.EditContext;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.domain.TriStateBitSet;
import org.bukkit.Material;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

final class TemplateLibrary {
    private final SkyRuntime sky;
    private final PermissionActions actions;

    TemplateLibrary(SkyRuntime sky, PermissionActions actions) {
        this.sky = sky;
        this.actions = actions;
    }

    void command(Player p, String args) {
        EditContext ctx = actions.requireContext(p, "templates");
        if (args.isBlank()) {
            library(p, ctx, "");
            return;
        }
        String[] parts = args.split(" +");
        switch (parts[0]) {
            case "for" -> {
                if (parts.length < 2) throw new SkyProblem("errors.invalid");
                library(p, ctx, role(ctx.data(), parts[1]));
            }
            case "show" -> {
                if (parts.length < 2) throw new SkyProblem("errors.invalid");
                show(p, ctx, PermissionActions.name(parts[1]));
            }
            case "choose" -> choose(p, ctx, parts.length > 1 ? PermissionActions.name(parts[1]) : "");
            case "use" -> {
                if (parts.length < 3) throw new SkyProblem("errors.invalid");
                use(p, ctx, role(ctx.data(), parts[1]), PermissionActions.name(parts[2]));
            }
            default -> {
                PermissionActions.requireOwner(ctx.data(), p.getUniqueId());
                if ("name".equals(parts[0])) {
                    if (parts.length < 2) throw new SkyProblem("errors.invalid");
                    String r = role(ctx.data(), parts[1]);
                    sky.menus.open(p, "template-name", Map.of("role", r, "role_label", sky.labels.roleName(p, r)));
                } else {
                    review(p, ctx, TemplateChange.parse(ctx.data(), ctx.worldKey(), parts));
                }
            }
        }
    }

    private String role(IslandData data, String name) {
        if (!data.roles.containsKey(name)) throw new SkyProblem("errors.unknown-role");
        return name;
    }

    private void list(Player p, EditContext ctx, String title, String permission, Function<IslandData, List<Supplier<Entry>>> content) {
        UUID islandId = ctx.data().id;
        String worldKey = ctx.worldKey();
        sky.menus.liveSlicedList(p, title, (view, offset, limit) -> {
            var current = sky.repo.cached(islandId);
            if (current == null || !current.members.containsKey(p.getUniqueId())
                    || !sky.flags.allowed(current, worldKey, p.getUniqueId(), permission)) return ViewDataSource.PageResult.EMPTY;
            if (!worldKey.equals(sky.skyWorlds.canonicalKey(p.getWorld()))) return ViewDataSource.PageResult.EMPTY;
            Island standing = sky.at(p.getLocation());
            if (standing == null || !standing.id().equals(islandId)) return ViewDataSource.PageResult.EMPTY;
            return ViewDataSource.mapPage(content.apply(current), offset, limit, Supplier::get);
        }, islandId);
    }

    void roles(Player p, EditContext ctx) {
        String title = sky.text(p, "menus.role-world", ctx.data().name, ctx.worldLabel());
        list(p, ctx, title, "permissions", d -> {
            var entries = new ArrayList<Supplier<Entry>>();
            boolean owner = d.owner.equals(p.getUniqueId());
            if (owner) {
                entries.add(() -> Entry.extension(SkyMenus.icon(Material.WRITABLE_BOOK, sky.text(p, "access.new-role"),
                        sky.text(p, "access.name-limit")), c -> sky.commands.run(p, "newrole", "")));
            }
            for (String key : d.roles.keySet().stream()
                    .sorted(Comparator.<String>comparingInt(k -> d.roles.get(k).priority()).reversed()
                            .thenComparing(Comparator.naturalOrder()))
                    .toList()) {
                entries.add(() -> Entry.extension(SkyMenus.icon(Material.BOOK, sky.labels.roleName(p, key),
                        sky.text(p, owner ? "access.role-tools" : "access.view-role",
                                binding(p, d, ctx.worldKey(), key), d.roles.get(key).priority())), c -> {
                    if (owner && c.isShiftClick() && !IslandPermissions.BUILTIN_ROLES.contains(key)) sky.commands.run(p, "delrole", key);
                    else if (owner && c.action() == MenuClick.Action.RIGHT) sky.commands.run(p, "roleedit", key);
                    else sky.commands.run(p, "expert", key);
                }));
            }
            return entries;
        });
    }

    private String binding(Player p, IslandData data, String worldKey, String role) {
        String id = TemplateChange.linkedTemplate(data, worldKey, role);
        return id == null ? sky.text(p, "access.independent") : sky.text(p, "access.bound", id.substring(id.indexOf('/') + 1));
    }

    private Entry entry(Player p, Material icon, String title, String hint, String args) {
        return Entry.extension(SkyMenus.icon(icon, title, hint), c -> sky.commands.run(p, "template", args));
    }

    private void library(Player p, EditContext ctx, String role) {
        String title = role.isEmpty() ? sky.text(p, "access.library-world", ctx.data().name, ctx.worldLabel())
                : sky.text(p, "access.for-world", sky.labels.roleName(p, role), ctx.data().name, ctx.worldLabel());
        list(p, ctx, title, "templates", d -> {
            List<Supplier<Entry>> items = new ArrayList<>();
            boolean owner = d.owner.equals(p.getUniqueId());
            if (owner) {
                String create = role.isEmpty() ? "choose" : "name " + role;
                items.add(() -> entry(p, Material.WRITABLE_BOOK, sky.text(p, "access.new"), sky.text(p, "access.save-hint"), create));
                if (!role.isEmpty() && TemplateChange.linkedTemplate(d, ctx.worldKey(), role) != null) {
                    items.add(() -> entry(p, Material.SHEARS, sky.text(p, "access.unlink"),
                            binding(p, d, ctx.worldKey(), role), "unlink " + role));
                }
            }
            for (String key : sky.flags.templates(d.id)) {
                String name = key.substring(key.indexOf('/') + 1);
                String open = !owner || role.isBlank() ? "show " + name : "use " + role + " " + name;
                items.add(() -> entry(p, Material.ENCHANTED_BOOK, name, references(p, d, key), open));
            }
            return items;
        });
    }

    private String references(Player p, IslandData d, String id) {
        List<String> refs = new ArrayList<>();
        for (var link : TemplateChange.linked(d, id)) {
            refs.add(sky.text(p, "access.world-role-ref", sky.labels.roleName(p, link.role()), sky.skyWorlds.label(p, link.worldKey())));
        }
        refs.sort(Comparator.naturalOrder());
        return sky.text(p, "access.references", refs.size(), actions.join(p, refs));
    }

    private void choose(Player p, EditContext ctx, String name) {
        PermissionActions.requireOwner(ctx.data(), p.getUniqueId());
        String title = sky.text(p, "access.choose-world", ctx.data().name, ctx.worldLabel());
        list(p, ctx, title, "templates", d -> d.roles.keySet().stream().sorted()
                .<Supplier<Entry>>map(role -> () -> entry(p, Material.BOOK, sky.labels.roleName(p, role), binding(p, d, ctx.worldKey(), role),
                        name.isEmpty() ? "name " + role : "use " + role + " " + name)).toList());
    }

    private void show(Player p, EditContext ctx, String name) {
        String id = ctx.data().id + "/" + name;
        if (!sky.flags.hasTemplate(id)) throw new SkyProblem("errors.template");
        String title = sky.text(p, "access.show-world", name, ctx.data().name, ctx.worldLabel());
        list(p, ctx, title, "templates", d -> templateEntries(p, d, ctx.worldKey(), name, id));
    }

    private List<Supplier<Entry>> templateEntries(Player p, IslandData d, String worldKey, String name, String id) {
        List<Supplier<Entry>> entries = new ArrayList<>();
        if (!sky.flags.hasTemplate(id)) return entries;
        boolean isOwner = d.owner.equals(p.getUniqueId());
        if (isOwner) {
            entries.add(() -> entry(p, Material.BOOKSHELF, sky.text(p, "access.choose"),
                    references(p, d, id), "choose " + name));
            entries.add(() -> entry(p, Material.LAVA_BUCKET, sky.text(p, "access.delete"),
                    sky.text(p, "access.delete-hint"), "delete " + name));
        }
        var policy = sky.flags.currentState();
        var bits = sky.flags.template(id);
        for (String key : sky.flags.keys()) {
            var flag = sky.flags.flag(key);
            if (flag == null || flag.domain() != FlagDomain.WORLD || !sky.flags.visible(worldKey, TargetScope.ROLE, key)) continue;
            var value = bits.value(flag.id());
            if (value == TriStateBitSet.Value.INHERIT && !isOwner) continue;
            boolean canEdit = isOwner && sky.flags.editable(worldKey, TargetScope.ROLE, key);
            entries.add(() -> Entry.extension(SkyMenus.icon(flagIcon(value), sky.labels.flagLabel(p, key),
                    sky.text(p, "permissions." + value.name())), c -> {
                if (!canEdit) return;
                actions.verifyStillHere(p, d.id, worldKey);
                var plan = new TemplateChange("toggle", key, id, d.id, worldKey, d.version);
                plan.commit(sky, p.getUniqueId(), policy).exceptionally(ex -> {
                    sky.commands.failure(p, ex);
                    return null;
                });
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

    static TriStateBitSet cycleFlag(IslandPermissions flags, String worldKey, String templateId, String key) {
        if (!flags.hasTemplate(templateId)) throw new SkyProblem("errors.template");
        var flag = flags.requireFlag(key);
        if (flag.domain() != FlagDomain.WORLD || !flags.editable(worldKey, TargetScope.ROLE, key)) {
            throw new SkyProblem("errors.flag-locked");
        }
        TriStateBitSet current = flags.template(templateId);
        return current.with(flag.id(), current.value(flag.id()).next());
    }

    private void use(Player p, EditContext ctx, String role, String name) {
        PermissionActions.requireOwner(ctx.data(), p.getUniqueId());
        if (!sky.flags.hasTemplate(ctx.data().id + "/" + name)) throw new SkyProblem("errors.template");
        String title = sky.text(p, "access.use-world", sky.labels.roleName(p, role), name, ctx.worldLabel());
        String args = role + " " + name;
        list(p, ctx, title, "templates", d -> List.of(
                () -> entry(p, Material.CHAINMAIL_CHESTPLATE, sky.text(p, "access.link"), sky.text(p, "access.link-hint"), "link " + args),
                () -> entry(p, Material.PAPER, sky.text(p, "access.copy"), sky.text(p, "access.copy-hint"), "copy " + args),
                () -> entry(p, Material.WRITABLE_BOOK, sky.text(p, "access.save"), sky.text(p, "access.save-hint"), "save " + args),
                () -> entry(p, Material.BOOK, name, references(p, d, d.id + "/" + name), "show " + name)));
    }

    private void review(Player p, EditContext ctx, TemplateChange plan) {
        IslandData d = ctx.data();
        var bits = plan.contents(sky.flags, d);
        String action = plan.action();
        if ("save".equals(action) && !sky.flags.hasTemplate(plan.id())) {
            sky.commands.done(p, plan.commit(sky, p.getUniqueId(), ctx.policy()));
            return;
        }
        String subject = plan.role().isEmpty() ? plan.name() : sky.text(p, "access.use", sky.labels.roleName(p, plan.role()), plan.name());
        String title = sky.text(p, "access.operation", sky.text(p, "access." + action), subject);
        String info = sky.text(p, "access.impact", sky.text(p, "access." + action + "-hint"),
                references(p, d, plan.id()), diff(p, ctx, plan, bits));
        sky.commands.review(p, d.id, title, info, actor -> {
            actions.verifyStillHere(actor, d.id, ctx.worldKey());
            sky.commands.done(actor, plan.commit(sky, actor.getUniqueId(), ctx.policy()));
        });
    }

    private String diff(Player p, EditContext ctx, TemplateChange plan, TriStateBitSet bits) {
        IslandData d = ctx.data();
        String worldKey = ctx.worldKey();
        var next = d.copy();
        plan.apply(sky.flags, next, bits);
        List<String> lines = new ArrayList<>();
        if ("save".equals(plan.action())) {
            var beforeLayers = new PermissionScope.Layers(TriStateBitSet.EMPTY, sky.flags.template(plan.id()), TriStateBitSet.EMPTY, "");
            var empty = new PermissionScope.Layers(TriStateBitSet.EMPTY, TriStateBitSet.EMPTY, TriStateBitSet.EMPTY, "");
            var old = new PermissionScope(sky.flags, worldKey, plan.role(), TargetScope.ROLE, false, null, beforeLayers, empty);
            lines.add(actions.difference(p, old, old.withLocal(bits, TriStateBitSet.EMPTY)));
            for (TemplateChange.WorldLink link : TemplateChange.linked(d, plan.id())) {
                var before = PermissionScope.of(sky.flags, d, link.worldKey(), link.role());
                var nextW = new PermissionScope.Layers(before.worldLayers().personal(), before.worldLayers().role(), bits, plan.name());
                var after = new PermissionScope(sky.flags, link.worldKey(), link.role(), TargetScope.ROLE, false, null,
                        nextW, before.islandLayers());
                String ref = sky.text(p, "access.world-role-ref", sky.labels.roleName(p, link.role()), sky.skyWorlds.label(p, link.worldKey()));
                lines.add(sky.text(p, "access.role-impact", ref, actions.difference(p, before, after)));
            }
        } else if (!"delete".equals(plan.action())) {
            var before = PermissionScope.of(sky.flags, d, worldKey, plan.role());
            var after = PermissionScope.of(sky.flags, next, worldKey, plan.role());
            lines.add(actions.difference(p, before, after));
        }
        return actions.join(p, lines);
    }
}
