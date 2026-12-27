package com.aether.sky.app.ui;

import com.aether.sky.api.Island;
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
    /** Verified editing context guaranteeing the actor is standing on their own island in a managed world. */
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
        cmd.player("expert", this::expert);
        cmd.player("copyworld", this::copyWorld);
    }

    /** Single authoritative guard requiring the player to stand on their own island in a managed world. */
    static EditContext requireStandingContext(SkyRuntime sky, Player p, String permission) {
        IslandData data = sky.access.require(p, permission);
        String worldKey = sky.worldDirectory.canonicalKey(p.getWorld());
        if (worldKey == null) throw new SkyProblem("errors.edit-here");
        Island standing = sky.at(p.getLocation());
        if (standing == null || !standing.id().equals(data.id())) throw new SkyProblem("errors.edit-here");
        return new EditContext(data, worldKey, sky.labels.worldLabel(p, worldKey), sky.flags.currentState());
    }

    EditContext requireContext(Player p, String permission) {
        return requireStandingContext(sky, p, permission);
    }

    EditContext ownerContext(Player p, String permission) {
        EditContext ctx = requireContext(p, permission);
        requireOwner(ctx.data(), p.getUniqueId());
        return ctx;
    }

    void verifyStillHere(Player p, UUID islandId, String worldKey) {
        if (!worldKey.equals(sky.worldDirectory.canonicalKey(p.getWorld()))) throw new SkyProblem("errors.edit-here");
        Island standing = sky.at(p.getLocation());
        if (standing == null || !standing.id().equals(islandId)) throw new SkyProblem("errors.edit-here");
    }

    static void requireOwner(IslandData data, UUID actor) {
        if (!data.owner().equals(actor)) throw new SkyProblem("errors.permissions");
    }

    static void validate(IslandData data, UUID actor, long version) {
        requireOwner(data, actor);
        if (data.version() != version) throw new SkyProblem("errors.stale");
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
        verifyStillHere(p, ctx.data().id(), ctx.worldKey());
        UUID actor = p.getUniqueId();
        var write = sky.repository().edit(ctx.data().id(), actor, Kind.SETTINGS, next -> {
            validate(next, actor, ctx.data().version());
            checkPolicy(sky, next, actor, ctx.policy(), "permissions");
            action.accept(next);
        });
        if (saved != null) write.thenRun(() -> sky.plugin.scheduler().runOnEntity(p, saved, null));
        cmd.done(p, write);
    }

    private void expert(Player p, String target) {
        EditContext ctx = requireContext(p, "permissions");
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
        String world = ctx.worldKey();
        if (parts.length == 2) {
            if (!template || !ctx.policy().dimensions().contains(parts[1])) throw new SkyProblem("errors.world");
            world = parts[1];
        }
        var scope = PermissionScope.of(sky.flags, ctx.data(), world, parts[0]);
        new PermissionEditor(ui, this, p, ctx, scope)
                .open(scope, ctx.data().name(), sky.labels.worldLabel(p, world));
    }

    private void copyWorld(Player p, String args) {
        var ctx = ownerContext(p, "permissions");
        var parts = args.strip().split(" +");
        if (parts.length != 4) throw new SkyProblem("errors.invalid");
        if (!ctx.policy().dimensions().contains(parts[1]) || !ctx.policy().dimensions().contains(parts[3])) {
            throw new SkyProblem("errors.world");
        }
        var source = ctx.data().requireTemplate(parts[0]);
        ctx.data().requireTemplate(parts[2]);
        var before = PermissionScope.of(sky.flags, ctx.data(), parts[3], parts[2]);
        var after = before.withLocal(source.world(parts[1]), before.localFor(FlagDomain.ISLAND));
        review(p, ctx, before, after, null);
    }

    private void newTemplate(Player p, String args) {
        EditContext ctx = ownerContext(p, "permissions");
        if (args.isBlank()) {
            ui.menus.open(p, "create-template");
            return;
        }
        String[] parts = args.split(" ");
        if (parts.length != 2) throw new SkyProblem("errors.policy-name");
        String key = PermissionScope.requireName(parts[0]);
        if (PermissionTemplate.SYSTEM.contains(key)) throw new SkyProblem("errors.reserved");
        int priority = parsePriority(parts[1]);
        commit(p, ctx, d -> {
            if (d.templates().size() >= sky.config().limits().maxTemplates()) throw new SkyProblem("errors.limit");
            if (d.templates().containsKey(key) || d.templates().values().stream().anyMatch(v -> v.name().equals(key))) {
                throw new SkyProblem("errors.duplicate");
            }
            d.putTemplate(key, new PermissionTemplate(key, priority, TriStateBitSet.EMPTY, Map.of()));
        }, () -> ui.commands.run(p, "expert", key));
    }

    private void renameTemplate(Player p, String args) {
        EditContext ctx = ownerContext(p, "permissions");
        String[] parts = args.split(" ");
        if (parts.length != 2) throw new SkyProblem("errors.policy-name");
        String oldKey = PermissionScope.requireName(parts[0]);
        String newKey = PermissionScope.requireName(parts[1]);
        if (PermissionTemplate.reserved(oldKey) || PermissionTemplate.reserved(newKey)) {
            throw new SkyProblem("errors.reserved");
        }
        if (!ctx.data().templates().containsKey(oldKey)) throw new SkyProblem("errors.unknown-template");
        commit(p, ctx, d -> {
            var value = d.requireTemplate(oldKey);
            if (d.templates().containsKey(newKey) || d.templates().values().stream().anyMatch(v -> v.name().equals(newKey))) {
                throw new SkyProblem("errors.duplicate");
            }
            d.putTemplate(oldKey, new PermissionTemplate(newKey, value.priority(), value.bits(), value.worlds()));
        }, () -> ui.commands.run(p, "expert", oldKey));
    }

    private void templatePriority(Player p, String args) {
        EditContext ctx = ownerContext(p, "permissions");
        String[] parts = args.split(" ");
        if (parts.length != 2) throw new SkyProblem("errors.invalid");
        String key = PermissionScope.requireName(parts[0]);
        if (PermissionTemplate.SYSTEM.contains(key)) throw new SkyProblem("errors.reserved");
        if (!ctx.data().templates().containsKey(key)) throw new SkyProblem("errors.unknown-template");
        int priority = parsePriority(parts[1]);
        commit(p, ctx, d -> {
            var existing = d.templates().get(key);
            if (existing == null) throw new SkyProblem("errors.unknown-template");
            d.putTemplate(key, new PermissionTemplate(existing.name(), priority, existing.bits(), existing.worlds()));
        }, null);
    }

    private static int parsePriority(String raw) {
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
        EditContext ctx = ownerContext(p, "permissions");
        String template = PermissionScope.requireName(raw.strip());
        if (PermissionTemplate.reserved(template)) throw new SkyProblem("errors.reserved");
        if (!ctx.data().templates().containsKey(template)) throw new SkyProblem("errors.unknown-template");
        String templateLabel = sky.labels.templateName(p, ctx.data(), template);
        cmd.confirm(p, sky.text(p, "access.delete-template", templateLabel), Component.text(templateLabel), viewer ->
                commit(viewer, ctx, d -> d.deleteTemplate(template), null));
    }

    private void templateEdit(Player p, String raw) {
        EditContext ctx = ownerContext(p, "permissions");
        String key = PermissionScope.requireName(raw.strip());
        var template = ctx.data().templates().get(key);
        if (template == null) throw new SkyProblem("errors.unknown-template");
        ui.menus.open(p, "template-edit", Map.of(
                "template", key,
                "template_label", sky.labels.templateName(p, ctx.data(), key),
                "name", ctx.data().name(),
                "world_label", ctx.worldLabel(),
                "priority", String.valueOf(template.priority()),
                "is_custom", String.valueOf(!PermissionTemplate.reserved(key))
        ));
    }

    private void preset(Player p, String arg) {
        EditContext ctx = ownerContext(p, "permissions");
        IslandData data = ctx.data();
        String worldKey = ctx.worldKey();
        var next = data.copy();
        sky.flags.preset(next, worldKey, arg);
        String chosenId = sky.flags.ensureWorld(next, worldKey).preset();
        String presetLabel = sky.labels.presetLabel(p, worldKey, chosenId);
        String title = sky.text(p, "access.preset-world", presetLabel, ctx.worldLabel());
        String info = sky.text(p, "access.preset-info", ctx.worldLabel(),
                sky.text(p, sky.flags.lockedIn(next, worldKey) ? "menus.private" : "menus.public"),
                difference(p, PermissionScope.of(sky.flags, data, worldKey, "visitor"),
                        PermissionScope.of(sky.flags, next, worldKey, "visitor")));
        cmd.review(p, data.id(), title, info, actor -> {
            commit(actor, ctx, d -> sky.flags.preset(d, worldKey, arg), null);
        });
    }

    private void flag(Player p, String args) {
        EditContext ctx = ownerContext(p, "permissions");
        String[] parts = args.split(" ");
        if (parts.length != 3) throw new SkyProblem("errors.invalid");
        Value state;
        try {
            state = Value.valueOf(parts[2].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new SkyProblem("errors.invalid");
        }
        String worldKey = ctx.worldKey();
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
        else commit(p, ctx, after::store, null);
    }

    void review(Player p, EditContext ctx, PermissionScope before, PermissionScope after, @Nullable Runnable saved) {
        requireOwner(ctx.data(), p.getUniqueId());
        String subject = ui.team.subject(p, before);
        String destination = sky.labels.worldLabel(p, before.worldKey());
        String title = sky.text(p, "access.apply-world", subject, destination);
        String info = sky.text(p, "access.change-info", subject, destination, difference(p, before, after));
        cmd.review(p, ctx.data().id(), title, info, actor -> {
            commit(actor, ctx, after::store, saved);
        });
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
