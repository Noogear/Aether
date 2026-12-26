package com.aether.sky.app;

import com.aether.engine.ui.menu.MenuClick;
import com.aether.engine.ui.view.core.ViewDataSource.Entry;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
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
                    sky.menus.open(p, "template-name", Map.of("role", r, "role_label", sky.roleName(p, r)));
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

    private void list(Player p, EditContext ctx, String title, String permission, Function<IslandData, List<Entry>> content) {
        UUID islandId = ctx.data().id;
        String worldKey = ctx.worldKey();
        sky.menus.liveList(p, title, () -> {
            var current = sky.repo.cached(islandId);
            if (current == null || !current.members.containsKey(p.getUniqueId())
                    || !sky.flags.allowed(current, worldKey, p.getUniqueId(), permission)) return List.of();
            if (!worldKey.equals(sky.skyWorlds.canonicalKey(p.getWorld()))) return List.of();
            Island standing = sky.at(p.getLocation());
            if (standing == null || !standing.id().equals(islandId)) return List.of();
            return content.apply(current);
        }, islandId);
    }

    void roles(Player p, EditContext ctx) {
        String title = sky.text(p, "menus.role-world", ctx.data().name, ctx.worldLabel());
        list(p, ctx, title, "permissions", d -> {
            var entries = new ArrayList<Entry>();
            boolean owner = d.owner.equals(p.getUniqueId());
            if (owner) {
                entries.add(Entry.extension(SkyMenus.icon(Material.WRITABLE_BOOK, sky.text(p, "access.new-role"),
                        sky.text(p, "access.name-limit")), c -> sky.commands.run(p, "newrole", "")));
            }
            for (String key : d.roles.keySet().stream()
                    .sorted(Comparator.<String>comparingInt(k -> d.roles.get(k).priority()).reversed()
                            .thenComparing(Comparator.naturalOrder()))
                    .toList()) {
                int prio = d.roles.get(key).priority();
                String lore = sky.text(p, owner ? "access.role-tools" : "access.view-role",
                        binding(p, d, ctx.worldKey(), key), prio);
                entries.add(Entry.extension(SkyMenus.icon(Material.BOOK, sky.roleName(p, key), lore), c -> {
                    if (owner && c.isShiftClick() && !IslandPermissions.BUILTIN_ROLES.contains(key)) sky.commands.run(p, "delrole", key);
                    else if (owner && c.action() == MenuClick.Action.RIGHT) sky.commands.run(p, "roleedit", key);
                    else sky.commands.run(p, "expert", key);
                }));
            }
            return entries;
        });
    }

    private String binding(Player p, IslandData data, String worldKey, String role) {
        IslandData.WorldAccess wa = data.world(worldKey);
        IslandData.WorldRole wr = wa == null ? null : wa.roles.get(role);
        String id = wr == null ? null : wr.template();
        return id == null ? sky.text(p, "access.independent") : sky.text(p, "access.bound", id.substring(id.indexOf('/') + 1));
    }

    private Entry entry(Player p, Material icon, String title, String hint, String args) {
        return Entry.extension(SkyMenus.icon(icon, title, hint), c -> sky.commands.run(p, "template", args));
    }

    private void library(Player p, EditContext ctx, String role) {
        String title = role.isEmpty() ? sky.text(p, "access.library-world", ctx.data().name, ctx.worldLabel())
                : sky.text(p, "access.for-world", sky.roleName(p, role), ctx.data().name, ctx.worldLabel());
        list(p, ctx, title, "templates", d -> {
            List<Entry> items = new ArrayList<>();
            boolean owner = d.owner.equals(p.getUniqueId());
            if (owner) {
                String create = role.isEmpty() ? "choose" : "name " + role;
                items.add(entry(p, Material.WRITABLE_BOOK, sky.text(p, "access.new"), sky.text(p, "access.save-hint"), create));
                if (!role.isEmpty() && isLinked(d, ctx.worldKey(), role)) {
                    items.add(entry(p, Material.SHEARS, sky.text(p, "access.unlink"),
                            binding(p, d, ctx.worldKey(), role), "unlink " + role));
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

    private static boolean isLinked(IslandData d, String worldKey, String role) {
        IslandData.WorldAccess wa = d.world(worldKey);
        return wa != null && wa.roles.containsKey(role) && wa.roles.get(role).template() != null;
    }

    private String references(Player p, IslandData d, String id) {
        List<String> refs = new ArrayList<>();
        d.worlds.forEach((wk, wa) -> wa.roles.forEach((roleKey, wr) -> {
            if (id.equals(wr.template())) {
                refs.add(sky.text(p, "access.world-role-ref", sky.roleName(p, roleKey), sky.skyWorlds.label(p, wk)));
            }
        }));
        refs.sort(Comparator.naturalOrder());
        return sky.text(p, "access.references", refs.size(), actions.join(p, refs));
    }

    private void choose(Player p, EditContext ctx, String name) {
        PermissionActions.requireOwner(ctx.data(), p.getUniqueId());
        String title = sky.text(p, "access.choose-world", ctx.data().name, ctx.worldLabel());
        list(p, ctx, title, "templates", d -> d.roles.keySet().stream().sorted()
                .map(role -> entry(p, Material.BOOK, sky.roleName(p, role), binding(p, d, ctx.worldKey(), role),
                        name.isEmpty() ? "name " + role : "use " + role + " " + name)).toList());
    }

    private void show(Player p, EditContext ctx, String name) {
        String id = ctx.data().id + "/" + name;
        if (!sky.flags.hasTemplate(id)) throw new SkyProblem("errors.template");
        String title = sky.text(p, "access.show-world", name, ctx.data().name, ctx.worldLabel());
        list(p, ctx, title, "templates", d -> templateEntries(p, d, ctx.worldKey(), name, id));
    }

    private List<Entry> templateEntries(Player p, IslandData d, String worldKey, String name, String id) {
        List<Entry> entries = new ArrayList<>();
        if (!sky.flags.hasTemplate(id)) return entries;
        boolean isOwner = d.owner.equals(p.getUniqueId());
        if (isOwner) {
            entries.add(entry(p, Material.BOOKSHELF, sky.text(p, "access.choose"),
                    references(p, d, id), "choose " + name));
            entries.add(entry(p, Material.LAVA_BUCKET, sky.text(p, "access.delete"),
                    sky.text(p, "access.delete-hint"), "delete " + name));
        }
        var bits = sky.flags.template(id);
        for (String key : sky.flags.keys()) {
            var flag = sky.flags.flag(key);
            if (flag == null || flag.domain() != FlagDomain.WORLD || !sky.flags.visible(worldKey, TargetScope.ROLE, key)) continue;
            var value = bits.value(flag.id());
            if (value == TriStateBitSet.Value.INHERIT && !isOwner) continue;
            boolean canEdit = isOwner && sky.flags.editable(worldKey, TargetScope.ROLE, key);
            entries.add(Entry.extension(SkyMenus.icon(flagIcon(value), sky.flagLabel(p, key),
                    sky.text(p, "permissions." + value.name())), c -> {
                if (canEdit) toggleTemplateFlag(p, d.id, worldKey, id, key);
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
        TriStateBitSet.Value nextVal = switch (current.value(flag.id())) {
            case INHERIT -> TriStateBitSet.Value.ALLOW;
            case ALLOW -> TriStateBitSet.Value.DENY;
            case DENY -> TriStateBitSet.Value.INHERIT;
        };
        return current.with(flag.id(), nextVal);
    }

    private void toggleTemplateFlag(Player p, UUID islandId, String worldKey, String id, String key) {
        actions.verifyStillHere(p, islandId, worldKey);
        UUID actor = p.getUniqueId();
        sky.repo.locked(islandId, () -> sky.repo.load(islandId).thenCompose(old -> {
            PermissionActions.validate(old, actor, -1L);
            TriStateBitSet nextBits = cycleFlag(sky.flags, worldKey, id, key);
            return sky.db().writeVoidAsync(s -> {
                int updated = s.update("UPDATE " + sky.storage().tables().templates + " SET entries_bits=? WHERE id=?",
                        ps -> ps.setBytes(1, nextBits.encode()).setString(2, id));
                if (updated != 1) throw new SkyProblem("errors.template");
            }).thenRun(() -> {
                sky.flags.templateChanged(id, nextBits);
                sky.changed(old.view(), old.view(), Kind.SETTINGS, actor);
            });
        })).whenComplete((v, ex) -> {
            if (ex != null) sky.commands.failure(p, ex);
        });
    }

    private void use(Player p, EditContext ctx, String role, String name) {
        PermissionActions.requireOwner(ctx.data(), p.getUniqueId());
        if (!sky.flags.hasTemplate(ctx.data().id + "/" + name)) throw new SkyProblem("errors.template");
        String title = sky.text(p, "access.use-world", sky.roleName(p, role), name, ctx.worldLabel());
        String args = role + " " + name;
        list(p, ctx, title, "templates", d -> List.of(
                entry(p, Material.CHAINMAIL_CHESTPLATE, sky.text(p, "access.link"), sky.text(p, "access.link-hint"), "link " + args),
                entry(p, Material.PAPER, sky.text(p, "access.copy"), sky.text(p, "access.copy-hint"), "copy " + args),
                entry(p, Material.WRITABLE_BOOK, sky.text(p, "access.save"), sky.text(p, "access.save-hint"), "save " + args),
                entry(p, Material.BOOK, name, references(p, d, d.id + "/" + name), "show " + name)));
    }

    private void review(Player p, EditContext ctx, TemplateChange plan) {
        IslandData d = ctx.data();
        var bits = plan.contents(sky.flags, d);
        String action = plan.action();
        if ("save".equals(action) && !sky.flags.hasTemplate(plan.id())) {
            sky.commands.done(p, plan.commit(sky, p.getUniqueId()));
            return;
        }
        String subject = plan.role().isEmpty() ? plan.name() : sky.text(p, "access.use", sky.roleName(p, plan.role()), plan.name());
        String title = sky.text(p, "access.operation", sky.text(p, "access." + action), subject);
        String info = sky.text(p, "access.impact", sky.text(p, "access." + action + "-hint"),
                references(p, d, plan.id()), diff(p, ctx, plan, bits));
        sky.commands.review(p, d.id, title, info, actor -> {
            actions.verifyStillHere(actor, d.id, ctx.worldKey());
            sky.commands.done(actor, plan.commit(sky, actor.getUniqueId()));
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
            for (TemplateChange.WorldLink link : plan.linked(d)) {
                var before = PermissionScope.of(sky.flags, d, link.worldKey(), link.role());
                var nextW = new PermissionScope.Layers(before.worldLayers().personal(), before.worldLayers().role(), bits, plan.name());
                var after = new PermissionScope(sky.flags, link.worldKey(), link.role(), TargetScope.ROLE, false, null,
                        nextW, before.islandLayers());
                String ref = sky.text(p, "access.world-role-ref", sky.roleName(p, link.role()), sky.skyWorlds.label(p, link.worldKey()));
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
