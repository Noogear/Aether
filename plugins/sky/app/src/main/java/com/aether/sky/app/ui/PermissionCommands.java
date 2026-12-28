package com.aether.sky.app.ui;

import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.permission.IslandPermissions;
import com.aether.sky.app.permission.PermissionScope;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.app.runtime.SkyRuntime;
import com.aether.sky.domain.TemplateHierarchy;
import com.aether.sky.domain.TriStateBitSet.Value;
import com.aether.sky.domain.TriStateBitSet;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

final class PermissionCommands {
    /** Island, dimension and policy captured when an edit starts. */
    record EditContext(IslandData data, String worldKey, String worldLabel, IslandPermissions.LiveState policy) {}

    private final SkyUi ui;
    private final SkyRuntime sky;
    private final SkyCommandRouter cmd;
    private final TemplateMenus library;
    final Cache<String, PermissionEditor.Draft> stash = Caffeine.newBuilder()
            .maximumSize(1024).expireAfterWrite(Duration.ofMinutes(5)).build();

    PermissionCommands(SkyUi ui) {
        this.ui = ui;
        sky = ui.runtime;
        cmd = ui.commands;
        library = new TemplateMenus(ui);
        sky.plugin.container().scope().onClose(stash::invalidateAll);
    }

    void install() {
        cmd.player("preset", this::preset);
        cmd.player("flag", this::flag);
        cmd.player("newtemplate", this::newTemplate);
        cmd.player("renametemplate", this::renameTemplate);
        cmd.player("templateprio", this::templatePriority);
        cmd.player("deltemplate", this::deleteTemplate);
        cmd.player("templateedit", this::templateEdit);
        cmd.player("access", (p, args) -> {
            var parts = args.split(" +", 2);
            if (!"visitors".equals(parts[0])) throw new SkyProblem("errors.invalid");
            expert(p, parts.length == 1 ? "visitor" : "visitor " + parts[1]);
        }, p -> java.util.List.of("visitors"));
        cmd.player("expert", this::expert);
        cmd.player("copyworld", this::copyWorld);
    }

    static EditContext context(SkyRuntime sky, Player p, String permission) {
        IslandData data = sky.access.require(p, permission);
        String worldKey = sky.worldDirectory.canonicalKey(p.getWorld());
        if (worldKey == null) worldKey = sky.primaryWorld();
        return new EditContext(data, worldKey, sky.labels.worldLabel(p, worldKey), sky.flags.requireLive());
    }

    static boolean editable(IslandData data, UUID actor, String target, @Nullable UUID member) {
        if (!data.members().containsKey(actor)) return false;
        int priority = 0;
        if (member != null) {
            if (!data.members().containsKey(member)) return false;
            priority = data.priority(member);
        } else if (!"rule".equals(target) && !"visitor".equals(target)) {
            var template = data.templates().get(target);
            if (template == null) return false;
            priority = template.priority();
        }
        return TemplateHierarchy.checkSuperior(data.priority(actor), priority) == TemplateHierarchy.Violation.NONE;
    }

    static void validate(IslandData data, UUID actor, long version, IslandPermissions flags) {
        if (data.version() != version) throw new SkyProblem("errors.stale");
        if (!data.members().containsKey(actor) || !flags.allowedIsland(data, actor, "permissions")) {
            throw new SkyProblem("errors.permissions");
        }
    }

    private static void checkTarget(IslandData data, UUID actor, String target, @Nullable UUID member) {
        if (!editable(data, actor, target, member)) throw new SkyProblem("errors.hierarchy");
    }

    static void checkPolicy(SkyRuntime sky, IslandData data, UUID actor, IslandPermissions.LiveState policy, String key) {
        if (policy != sky.flags.currentState() || !sky.repository().directory.active(data.id())) throw new SkyProblem("errors.stale");
        if (!sky.flags.allowedIsland(data, actor, key)) throw new SkyProblem("errors.denied", key);
    }

    static void checkLadder(TemplateHierarchy.Violation violation) {
        if (violation == TemplateHierarchy.Violation.HIERARCHY) throw new SkyProblem("errors.hierarchy");
        if (violation == TemplateHierarchy.Violation.PRIORITY) throw new SkyProblem("errors.priority");
    }

    private void commit(Player p, EditContext ctx, Consumer<IslandData> action, @Nullable Runnable saved) {
        UUID actor = p.getUniqueId();
        var write = sky.repository().edit(ctx.data().id(), actor, Kind.SETTINGS, next -> {
            validate(next, actor, ctx.data().version(), sky.flags);
            checkPolicy(sky, next, actor, ctx.policy(), "permissions");
            action.accept(next);
            sky.flags.checkDelegation(ctx.data(), next, actor);
        });
        if (saved != null) write.thenRun(() -> sky.plugin.scheduler().runOnEntity(p, saved, null));
        cmd.done(p, write);
    }

    private void expert(Player p, String target) {
        EditContext ctx = context(sky, p, "permissions");
        if (target.isBlank()) {
            library.templates(p, ctx);
            return;
        }
        var parts = target.strip().split(" +");
        if (parts.length > 2) throw new SkyProblem("errors.invalid");
        boolean template = ctx.data().templates().containsKey(parts[0]);
        if (template && parts.length == 1) {
            library.dimensions(p, ctx, parts[0]);
            return;
        }
        String world = world(ctx, parts, 1);
        var scope = PermissionScope.of(sky.flags, ctx.data(), world, parts[0]);
        new PermissionEditor(ui, this, p, ctx, scope)
                .open(scope, ctx.data().view().displayName(), sky.labels.worldLabel(p, world));
    }

    private void copyWorld(Player p, String args) {
        var ctx = context(sky, p, "permissions");
        var parts = args.strip().split(" +");
        if (parts.length != 4) throw new SkyProblem("errors.invalid");
        if (!ctx.policy().dimensions().contains(parts[1]) || !ctx.policy().dimensions().contains(parts[3])) {
            throw new SkyProblem("errors.world");
        }
        var source = ctx.data().requireTemplate(parts[0]);
        checkTarget(ctx.data(), p.getUniqueId(), parts[0], null);
        ctx.data().requireTemplate(parts[2]);
        var before = PermissionScope.of(sky.flags, ctx.data(), parts[3], parts[2]);
        var after = before.withLocal(source.world(parts[1]), before.localFor(FlagDomain.ISLAND));
        review(p, ctx, before, after, null);
    }

    private void newTemplate(Player p, String args) {
        EditContext ctx = context(sky, p, "permissions");
        if (args.isBlank()) {
            ui.menus.open(p, "create-template");
            return;
        }
        String[] parts = args.split(" +");
        if (parts.length != 2) throw new SkyProblem("errors.policy-name");
        String key = PermissionScope.requireName(parts[0]);
        if (PermissionTemplate.SYSTEM.contains(key)) throw new SkyProblem("errors.reserved");
        int priority = parsePriority(parts[1]);
        commit(p, ctx, d -> {
            checkLadder(TemplateHierarchy.checkSuperior(d.priority(p.getUniqueId()), 0, priority));
            createTemplate(d, key, priority, sky.config().limits().maxTemplates());
        }, () -> ui.commands.run(p, "expert", key));
    }

    static void createTemplate(IslandData d, String key, int priority, int limit) {
        if (!PermissionTemplate.validId(key)) throw new SkyProblem("errors.reserved");
        if (d.templates().size() >= limit) throw new SkyProblem("errors.limit");
        if (d.templates().containsKey(key) || d.templates().values().stream().anyMatch(v -> v.name().equals(key))) {
            throw new SkyProblem("errors.duplicate");
        }
        d.putTemplate(key, new PermissionTemplate(key, priority, TriStateBitSet.EMPTY, Map.of()));
    }

    private void renameTemplate(Player p, String args) {
        EditContext ctx = context(sky, p, "permissions");
        String[] parts = args.split(" +");
        if (parts.length != 2) throw new SkyProblem("errors.policy-name");
        String oldKey = PermissionScope.requireName(parts[0]);
        String newKey = PermissionScope.requireName(parts[1]);
        if (PermissionTemplate.reserved(oldKey) || PermissionTemplate.reserved(newKey)) {
            throw new SkyProblem("errors.reserved");
        }
        if (!ctx.data().templates().containsKey(oldKey)) throw new SkyProblem("errors.unknown-template");
        commit(p, ctx, d -> {
            checkTarget(d, p.getUniqueId(), oldKey, null);
            var value = d.requireTemplate(oldKey);
            if (d.templates().containsKey(newKey) || d.templates().values().stream().anyMatch(v -> v.name().equals(newKey))) {
                throw new SkyProblem("errors.duplicate");
            }
            d.putTemplate(oldKey, new PermissionTemplate(newKey, value.priority(), value.bits(), value.worlds()));
        }, () -> ui.commands.run(p, "expert", oldKey));
    }

    private void templatePriority(Player p, String args) {
        EditContext ctx = context(sky, p, "permissions");
        String[] parts = args.split(" +");
        if (parts.length != 2) throw new SkyProblem("errors.invalid");
        String key = PermissionScope.requireName(parts[0]);
        if (PermissionTemplate.SYSTEM.contains(key)) throw new SkyProblem("errors.reserved");
        if (!ctx.data().templates().containsKey(key)) throw new SkyProblem("errors.unknown-template");
        int priority = parsePriority(parts[1]);
        commit(p, ctx, d -> {
            var existing = d.templates().get(key);
            if (existing == null) throw new SkyProblem("errors.unknown-template");
            checkLadder(TemplateHierarchy.checkSuperior(d.priority(p.getUniqueId()), existing.priority(), priority));
            d.putTemplate(key, new PermissionTemplate(existing.name(), priority, existing.bits(), existing.worlds()));
        }, null);
    }

    static int parsePriority(String raw) {
        int priority;
        try {
            priority = Integer.parseInt(raw);
        } catch (NumberFormatException invalid) {
            throw new SkyProblem("errors.priority");
        }
        checkLadder(TemplateHierarchy.checkCustom(priority));
        return priority;
    }

    private void deleteTemplate(Player p, String raw) {
        EditContext ctx = context(sky, p, "permissions");
        String template = PermissionScope.requireName(raw.strip());
        if (PermissionTemplate.reserved(template)) throw new SkyProblem("errors.reserved");
        if (!ctx.data().templates().containsKey(template)) throw new SkyProblem("errors.unknown-template");
        String templateLabel = sky.labels.templateName(p, ctx.data(), template);
        cmd.danger(p, sky.text(p, "access.delete-template", templateLabel), Component.text(templateLabel), viewer ->
                commit(viewer, ctx, d -> removeTemplate(d, viewer.getUniqueId(), template), null));
    }

    static void removeTemplate(IslandData data, UUID actor, String key) {
        checkTarget(data, actor, key, null);
        if (data.members().values().stream().anyMatch(m -> key.equals(m.template()))) {
            checkTarget(data, actor, "member", null);
        }
        if (data.coops().values().stream().anyMatch(c -> key.equals(c.template()))) {
            checkTarget(data, actor, "coop", null);
        }
        data.deleteTemplate(key);
    }

    private void templateEdit(Player p, String raw) {
        EditContext ctx = context(sky, p, "permissions");
        String key = PermissionScope.requireName(raw.strip());
        var template = ctx.data().templates().get(key);
        if (template == null) throw new SkyProblem("errors.unknown-template");
        checkTarget(ctx.data(), p.getUniqueId(), key, null);
        ui.menus.open(p, "template-edit", Map.of(
                "template", key,
                "template_label", sky.labels.templateName(p, ctx.data(), key),
                "world_label", ctx.worldLabel(),
                "priority", String.valueOf(template.priority()),
                "is_custom", String.valueOf(!PermissionTemplate.reserved(key))
        ));
    }

    static String world(EditContext ctx, String[] parts, int required) {
        if (parts.length == required) return ctx.worldKey();
        if (parts.length != required + 1) throw new SkyProblem("errors.invalid");
        if (!ctx.policy().dimensions().contains(parts[required])) throw new SkyProblem("errors.world");
        return parts[required];
    }

    private void preset(Player p, String arg) {
        EditContext ctx = context(sky, p, "permissions");
        IslandData data = ctx.data();
        var parts = arg.split(" +");
        String worldKey = world(ctx, parts, 1);
        String worldLabel = sky.labels.worldLabel(p, worldKey);
        checkTarget(data, p.getUniqueId(), "visitor", null);
        var next = data.copy();
        sky.flags.preset(next, worldKey, parts[0]);
        String chosenId = sky.flags.ensureWorld(next, worldKey).preset();
        String presetLabel = sky.labels.presetLabel(p, worldKey, chosenId);
        String title = sky.text(p, "access.preset-world", presetLabel, worldLabel);
        String info = sky.text(p, "access.preset-info", worldLabel,
                sky.text(p, sky.flags.lockedIn(next, worldKey) ? "menus.private" : "menus.public"),
                difference(p, PermissionScope.of(sky.flags, data, worldKey, "visitor"),
                        PermissionScope.of(sky.flags, next, worldKey, "visitor")));
        cmd.review(p, data.id(), title, info, actor -> {
            commit(actor, ctx, d -> sky.flags.preset(d, worldKey, parts[0]), null);
        });
    }

    private void flag(Player p, String args) {
        EditContext ctx = context(sky, p, "permissions");
        String[] parts = args.split(" +");
        String worldKey = world(ctx, parts, 3);
        Value state;
        try {
            state = Value.valueOf(parts[2].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new SkyProblem("errors.invalid");
        }
        PermissionScope scope = PermissionScope.of(sky.flags, ctx.data(), worldKey, parts[0]);
        String key = parts[1];
        var policy = ctx.policy().policy(worldKey);
        var flag = ctx.policy().flags().get(key);
        if (flag == null || !policy.visible(scope.kind(), flag)) throw new SkyProblem("errors.invalid");
        if (policy.readOnly(scope.kind(), flag)) throw new SkyProblem("errors.flag-locked");
        PermissionScope after = scope.withFlag(flag, state);
        boolean sensitive = flag.membersOnly() || flag.parentKey().isEmpty()
                || "permissions".equals(key) || scope.kind() == TargetScope.RULE;
        if (sensitive) review(p, ctx, scope, after, null);
        else apply(p, ctx, after, null);
    }

    void review(Player p, EditContext ctx, PermissionScope before, PermissionScope after, @Nullable Runnable saved) {
        checkTarget(ctx.data(), p.getUniqueId(), after.target(), after.member());
        String subject = ui.team.subject(p, before);
        String destination = sky.labels.worldLabel(p, before.worldKey());
        String title = sky.text(p, "access.apply-world", subject, destination);
        String info = sky.text(p, "access.change-info", subject, destination, difference(p, before, after));
        cmd.review(p, ctx.data().id(), title, info, actor -> apply(actor, ctx, after, saved));
    }

    private void apply(Player p, EditContext ctx, PermissionScope after, @Nullable Runnable saved) {
        UUID actor = p.getUniqueId();
        commit(p, ctx, d -> {
            checkTarget(d, actor, after.target(), after.member());
            after.store(d);
        }, saved);
    }

    String difference(Player p, PermissionScope before, PermissionScope after) {
        List<String> changes = new ArrayList<>();
        for (var flag : before.visible().flags()) {
            String key = flag.key();
            Value beforeLocal = before.localValue(flag);
            Value afterLocal = after.localValue(flag);
            boolean changed = beforeLocal != afterLocal;
            boolean allowed = after.explain(flag).allowed();
            if (!changed && before.explain(flag).allowed() == allowed) continue;
            String state = sky.text(p, "permissions." + afterLocal.name());
            String label = sky.labels.flagLabel(p, key);
            if (flag.domain() == FlagDomain.ISLAND) {
                label = sky.text(p, "access.island-tag", label);
            }
            changes.add(sky.text(p, "access.diff", label, state, sky.text(p, allowed ? "yes" : "no")));
        }
        return join(p, changes);
    }

    String join(Player p, List<String> names) {
        return names.isEmpty() ? sky.text(p, "access.none") : String.join(sky.text(p, "divider"), names);
    }
}
