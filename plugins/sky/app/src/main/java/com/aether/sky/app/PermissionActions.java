package com.aether.sky.app;

import net.kyori.adventure.text.Component;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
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
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

final class PermissionActions {
    private static final Pattern NAME = Pattern.compile("[\\p{L}0-9_-]{1,24}");

    /** Verified editing context guaranteeing the actor is standing on their own island in a managed world. */
    record EditContext(IslandData data, String worldKey, String worldLabel, IslandPermissions.LiveState policy) {}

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
        cmd.player("roleedit", this::roleEdit);
        cmd.player("template", library::command);
        cmd.player("expert", this::expert);
    }

    static String name(String raw) {
        if (!NAME.matcher(raw).matches()) throw new SkyProblem("errors.policy-name");
        return raw;
    }

    /** Single authoritative guard requiring the player to stand on their own island in a managed world. */
    static EditContext requireStandingContext(SkyRuntime sky, Player p, String permission) {
        IslandData data = sky.access.require(p, permission);
        String worldKey = sky.skyWorlds.canonicalKey(p.getWorld());
        if (worldKey == null) throw new SkyProblem("errors.edit-here");
        Island standing = sky.at(p.getLocation());
        if (standing == null || !standing.id().equals(data.id)) throw new SkyProblem("errors.edit-here");
        return new EditContext(data, worldKey, sky.skyWorlds.label(p, worldKey), sky.flags.currentState());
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
        if (!worldKey.equals(sky.skyWorlds.canonicalKey(p.getWorld()))) throw new SkyProblem("errors.edit-here");
        Island standing = sky.at(p.getLocation());
        if (standing == null || !standing.id().equals(islandId)) throw new SkyProblem("errors.edit-here");
    }

    static void requireOwner(IslandData data, UUID actor) {
        if (!data.owner.equals(actor)) throw new SkyProblem("errors.permissions");
    }

    static void validate(IslandData data, UUID actor, long version) {
        requireOwner(data, actor);
        if (data.version != version) throw new SkyProblem("errors.stale");
    }

    static void checkPolicy(SkyRuntime sky, IslandData data, UUID actor, IslandPermissions.LiveState policy, String key) {
        if (policy != sky.flags.currentState() || sky.lifecycle.frozen.contains(data.id)) throw new SkyProblem("errors.stale");
        if (!sky.flags.allowedIsland(data, actor, key)) throw new SkyProblem("errors.denied", key);
    }

    static void checkLadder(RoleLadder.Violation violation) {
        if (violation == RoleLadder.Violation.HIERARCHY) throw new SkyProblem("errors.hierarchy");
        if (violation == RoleLadder.Violation.PRIORITY) throw new SkyProblem("errors.priority");
    }

    private void commit(Player p, EditContext ctx, Consumer<IslandData> action, @Nullable Runnable saved) {
        verifyStillHere(p, ctx.data().id, ctx.worldKey());
        UUID actor = p.getUniqueId();
        var write = sky.repo.edit(ctx.data().id, actor, Kind.SETTINGS, next -> {
            validate(next, actor, ctx.data().version);
            checkPolicy(sky, next, actor, ctx.policy(), "permissions");
            action.accept(next);
        });
        if (saved != null) write.thenRun(() -> sky.plugin.scheduler().runOnEntity(p, saved, null));
        cmd.done(p, write);
    }

    private void expert(Player p, String target) {
        EditContext ctx = requireContext(p, "permissions");
        if (target.isBlank()) {
            library.roles(p, ctx);
            return;
        }
        PermissionScope scope = PermissionScope.of(sky.flags, ctx.data(), ctx.worldKey(), target);
        new PermissionEditor(sky, this, p, ctx, scope)
                .open(scope, ctx.data().name, ctx.worldLabel());
    }

    private void newRole(Player p, String args) {
        EditContext ctx = ownerContext(p, "permissions");
        if (args.isBlank()) {
            sky.menus.open(p, "create-role");
            return;
        }
        String[] parts = args.split(" ");
        if (parts.length != 2) throw new SkyProblem("errors.policy-name");
        String key = name(parts[0]);
        if (IslandPermissions.SYSTEM_SCOPES.contains(key)) throw new SkyProblem("errors.reserved");
        int priority = parsePriority(parts[1]);
        commit(p, ctx, d -> {
            if (d.roles.size() >= sky.config.limits().maxRoles()) throw new SkyProblem("errors.limit");
            if (d.roles.putIfAbsent(key, new IslandData.Role(priority, TriStateBitSet.EMPTY)) != null) {
                throw new SkyProblem("errors.duplicate");
            }
            for (IslandData.WorldAccess wa : d.worlds.values()) {
                wa.roles.putIfAbsent(key, new IslandData.WorldRole(TriStateBitSet.EMPTY, null));
            }
        }, () -> sky.commands.run(p, "expert", key));
    }

    private void renameRole(Player p, String args) {
        EditContext ctx = ownerContext(p, "permissions");
        String[] parts = args.split(" ");
        if (parts.length != 2) throw new SkyProblem("errors.policy-name");
        String oldKey = name(parts[0]);
        String newKey = name(parts[1]);
        if (IslandPermissions.RESERVED_ROLES.contains(oldKey) || IslandPermissions.RESERVED_ROLES.contains(newKey)) {
            throw new SkyProblem("errors.reserved");
        }
        if (!ctx.data().roles.containsKey(oldKey)) throw new SkyProblem("errors.unknown-role");
        commit(p, ctx, d -> {
            if (!d.roles.containsKey(oldKey)) throw new SkyProblem("errors.unknown-role");
            if (d.roles.containsKey(newKey)) throw new SkyProblem("errors.duplicate");
            d.renameRoleEverywhere(oldKey, newKey);
        }, () -> sky.commands.run(p, "expert", newKey));
    }

    private void rolePriority(Player p, String args) {
        EditContext ctx = ownerContext(p, "permissions");
        String[] parts = args.split(" ");
        if (parts.length != 2) throw new SkyProblem("errors.invalid");
        String key = name(parts[0]);
        if (IslandPermissions.SYSTEM_SCOPES.contains(key)) throw new SkyProblem("errors.reserved");
        if (!ctx.data().roles.containsKey(key)) throw new SkyProblem("errors.unknown-role");
        int priority = parsePriority(parts[1]);
        commit(p, ctx, d -> {
            var existing = d.roles.get(key);
            if (existing == null) throw new SkyProblem("errors.unknown-role");
            d.roles.put(key, new IslandData.Role(priority, existing.bits()));
        }, null);
    }

    private static int parsePriority(String raw) {
        int priority;
        try {
            priority = Integer.parseInt(raw);
        } catch (NumberFormatException invalid) {
            throw new SkyProblem("errors.priority");
        }
        checkLadder(RoleLadder.checkCustom(priority));
        return priority;
    }

    private void deleteRole(Player p, String raw) {
        EditContext ctx = ownerContext(p, "permissions");
        String role = name(raw.strip());
        if (IslandPermissions.RESERVED_ROLES.contains(role)) throw new SkyProblem("errors.reserved");
        if (!ctx.data().roles.containsKey(role)) throw new SkyProblem("errors.unknown-role");
        String roleLabel = sky.labels.roleName(p, role);
        cmd.confirm(p, sky.text(p, "access.delete-role", roleLabel), Component.text(roleLabel), () ->
                commit(p, ctx, d -> d.deleteRoleEverywhere(role), null));
    }

    private void roleEdit(Player p, String raw) {
        EditContext ctx = ownerContext(p, "permissions");
        String key = name(raw.strip());
        var role = ctx.data().roles.get(key);
        if (role == null) throw new SkyProblem("errors.unknown-role");
        sky.menus.open(p, "role-edit", Map.of(
                "role", key,
                "role_label", sky.labels.roleName(p, key),
                "name", ctx.data().name,
                "world_label", ctx.worldLabel(),
                "priority", String.valueOf(role.priority()),
                "is_custom", String.valueOf(!IslandPermissions.RESERVED_ROLES.contains(key))
        ));
    }

    private void preset(Player p, String arg) {
        EditContext ctx = ownerContext(p, "permissions");
        IslandData data = ctx.data();
        String worldKey = ctx.worldKey();
        var next = data.copy();
        sky.flags.preset(next, worldKey, arg);
        String chosenId = next.ensureWorld(worldKey, sky.flags).preset;
        String presetLabel = sky.labels.presetLabel(p, worldKey, chosenId);
        String title = sky.text(p, "access.preset-world", presetLabel, ctx.worldLabel());
        String info = sky.text(p, "access.preset-info", ctx.worldLabel(),
                sky.text(p, next.lockedIn(worldKey, sky.flags) ? "menus.private" : "menus.public"),
                difference(p, PermissionScope.of(sky.flags, data, worldKey, "visitor"),
                        PermissionScope.of(sky.flags, next, worldKey, "visitor")));
        cmd.review(p, data.id, title, info, actor -> {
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
        if (!sky.flags.visible(worldKey, scope.kind(), key)) throw new SkyProblem("errors.invalid");
        if (!sky.flags.editable(worldKey, scope.kind(), key)) throw new SkyProblem("errors.flag-locked");
        PermissionScope after = scope.withFlag(key, state);
        boolean sensitive = sky.flags.restricted(key) || sky.flags.requireFlag(key).parentKey().isEmpty()
                || "permissions".equals(key) || "templates".equals(key) || scope.kind() == TargetScope.RULE;
        if (sensitive) review(p, ctx, scope, after, null);
        else commit(p, ctx, after::store, null);
    }

    void review(Player p, EditContext ctx, PermissionScope before, PermissionScope after, @Nullable Runnable saved) {
        requireOwner(ctx.data(), p.getUniqueId());
        String subject = before.title(sky, p);
        String title = sky.text(p, "access.apply-world", subject, ctx.worldLabel());
        String info = sky.text(p, "access.change-info", subject, ctx.worldLabel(), difference(p, before, after));
        cmd.review(p, ctx.data().id, title, info, actor -> {
            commit(actor, ctx, after::store, saved);
        });
    }

    String difference(Player p, PermissionScope before, PermissionScope after) {
        List<String> changes = new ArrayList<>();
        String worldKey = before.worldKey();
        for (String key : sky.flags.keys()) {
            if (!sky.flags.visible(worldKey, before.kind(), key)) continue;
            Value beforeLocal = before.localValue(key);
            Value afterLocal = after.localValue(key);
            boolean changed = beforeLocal != afterLocal;
            boolean allowed = after.explain(key).allowed();
            if (!changed && before.explain(key).allowed() == allowed) continue;
            String state = sky.text(p, "permissions." + afterLocal.name());
            String label = sky.labels.flagLabel(p, key);
            if (sky.flags.requireFlag(key).domain() == FlagDomain.ISLAND) {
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
