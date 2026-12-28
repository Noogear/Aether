package com.aether.sky.app.permission;

import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.app.permission.IslandPermissions.LiveState;
import com.aether.sky.app.permission.PermissionCompiler.Inputs;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.domain.TriStateBitSet.Value;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/** Compares a proposed grant against the editor's pre-edit rights in the same dimension. */
final class PermissionDelegation {
    private final LiveState state;
    private final IslandPolicy policy;
    private final Inputs editor;
    private final String world;

    PermissionDelegation(LiveState state, IslandData data, UUID actor, String world) {
        this.state = state;
        this.world = world;
        this.policy = state.policy(world);
        var member = data.members().get(actor);
        if (member == null || data.bans().contains(actor)) throw new SkyProblem("errors.membership");
        this.editor = PermissionCompiler.subject(data, world, actor, member, policy);
    }

    void edits(IslandData before, IslandData after) {
        check(PermissionCompiler.visitor(before.world(world), policy), PermissionCompiler.visitor(after.world(world), policy), true);
        if (before.templates() != after.templates()) {
            after.templates().forEach((name, template) -> {
                var old = before.templates().get(name);
                if (old == null || old == template) return;
                check(PermissionCompiler.inputs(before, world, old, null, false),
                        PermissionCompiler.inputs(after, world, template, null, false), true);
            });
        }
        // A personal parent denial can mask a template grant, and vice versa.
        after.members().forEach((id, member) -> {
            if (id.equals(after.owner())) return;
            check(PermissionCompiler.subject(before, world, id, before.members().get(id), policy),
                    PermissionCompiler.subject(after, world, id, member, policy), false);
        });
        // Template deletion can reassign collaborators to the default template.
        after.coops().forEach((id, grant) -> {
            var old = before.coops().get(id);
            if (old == null || old.template().equals(grant.template())) return;
            check(PermissionCompiler.inputs(before, world, before.requireTemplate(old.template()), null, true),
                    PermissionCompiler.inputs(after, world, after.requireTemplate(grant.template()), null, true), false);
        });
    }

    void assignment(IslandData data, @Nullable UUID member, String template) {
        var before = member == null ? null : PermissionCompiler.subject(data, world, member, data.members().get(member), policy);
        check(before, PermissionCompiler.inputs(data, world, data.requireTemplate(template), member, member == null), false);
    }

    void opening(IslandData data) {
        var access = PermissionCompiler.visitor(data.world(world), policy);
        check(null, new Inputs(PermissionCompiler.Audience.VISITOR, access.personal(), access.island(),
                access.local(), access.spatial()), false);
    }

    private void check(@Nullable Inputs before, Inputs after, boolean template) {
        if (after.equals(before)) return;
        for (var flag : state.orderedFlags()) {
            if (flag.rule() || editor.allows(policy, flag)) continue;
            if (before != null && newAllowance(before, after, flag, template)
                    || after.allows(policy, flag) && (before == null || !before.allows(policy, flag))) {
                throw new SkyProblem("errors.denied", flag.key());
            }
        }
    }

    // Even a grant masked by a parent denial must be authorized before it is stored.
    private static boolean newAllowance(Inputs before, Inputs after, Flag flag, boolean template) {
        int id = flag.id();
        if (flag.domain() == FlagDomain.ISLAND) {
            return after.personal().value(id) == Value.ALLOW && before.personal().value(id) != Value.ALLOW
                    || template && after.island().value(id) == Value.ALLOW && before.island().value(id) != Value.ALLOW;
        }
        return after.local().value(id) == Value.ALLOW && before.local().value(id) != Value.ALLOW
                || template && after.spatial().value(id) == Value.ALLOW && before.spatial().value(id) != Value.ALLOW;
    }
}
