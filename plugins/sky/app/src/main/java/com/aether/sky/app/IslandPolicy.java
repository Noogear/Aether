package com.aether.sky.app;

import com.aether.sky.app.ActionTargetClassifier.Key;
import com.aether.sky.app.IslandPermissions.Flag;
import com.aether.sky.app.policy.CompiledWorldPolicy;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.domain.TriStateBitSet;
import com.aether.sky.domain.TriStateBitSet.Value;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;
import static com.aether.sky.domain.TriStateBitSet.NO_PARENT;
import static com.aether.sky.domain.TriStateBitSet.Value.ALLOW;
import static com.aether.sky.domain.TriStateBitSet.Value.DENY;

/** Bound once per configured world. A decision never re-reads the live policy. */
record IslandPolicy(CompiledWorldPolicy global, CompiledWorldPolicy world, PermissionRegistryStore registry,
                    @Nullable Flag[] byId, ActionTargetClassifier classifier) {

    private CompiledWorldPolicy policy(Flag f) {
        return f.domain() == FlagDomain.ISLAND ? global : world;
    }

    boolean serverDenied(Flag f) {
        if (policy(f).forced().value(f.id()) == DENY) return true;
        return f.parent() != NO_PARENT && policy(byId[f.parent()]).forced().value(f.parent()) == DENY;
    }

    boolean rule(IslandData data, String key, Key action) {
        return rule(data.world(key), classifier.fixed(action).primary());
    }

    boolean rule(IslandData.@Nullable WorldAccess access, Flag f) {
        if (f.parent() != NO_PARENT && world.forced().value(f.parent()) == DENY) return false;
        var forced = world.forced().value(f.id());
        if (forced != Value.INHERIT) return forced == ALLOW;
        var rules = access == null ? world.seed().initialRules() : access.rules;
        var local = rules.value(f.id());
        return (local == Value.INHERIT ? world.defaults().value(f.id()) : local) == ALLOW;
    }

    /** The first failing flag determines the reason. Environment checks have no role overrides. */
    @Nullable Flag denied(IslandData data, IslandData.@Nullable WorldAccess access, UUID actor,
                          Flag first, @Nullable Flag second) {
        if (first.rule()) return rule(access, first) && data.mayEnter(access, world, actor) ? null : first;
        if (data.owner.equals(actor)) {
            if (serverDenied(first)) return first;
            return second != null && serverDenied(second) ? second : null;
        }
        // For everyone else, forced values already lead both the child and parent resolution.
        if (!data.bans.isEmpty() && data.bans.contains(actor)) return first;
        return nonOwner(data, access, actor, first, second);
    }

    private @Nullable Flag nonOwner(IslandData data, IslandData.@Nullable WorldAccess access, UUID actor,
                                    Flag first, @Nullable Flag second) {
        var member = data.members.get(actor);
        if (member != null) return memberDenied(data, access, actor, member.role(), member.bits(), first, second);
        if (first.membersOnly()) return first;
        var grant = data.coops.isEmpty() ? null : data.coops.get(actor);
        if (grant != null && grant.expires() > System.currentTimeMillis()) {
            return memberDenied(data, access, null, grant.role(), EMPTY, first, second);
        }
        return visitorDenied(access, first, second);
    }

    private @Nullable Flag visitorDenied(IslandData.@Nullable WorldAccess access, Flag first, @Nullable Flag second) {
        if (first.domain() == FlagDomain.ISLAND || (access == null ? world.defaultLocked() : access.locked)) return first;
        var bits = access == null ? Objects.requireNonNull(world.preset(world.seed().defaultPreset())).visitors() : access.visitors;
        if (!allows(first, bits, EMPTY, EMPTY, EMPTY, EMPTY)) return first;
        if (second == null) return null;
        return second.domain() == FlagDomain.ISLAND || !allows(second, bits, EMPTY, EMPTY, EMPTY, EMPTY) ? second : null;
    }

    private @Nullable Flag memberDenied(IslandData d, IslandData.@Nullable WorldAccess access,
                                      @Nullable UUID member, String role, TriStateBitSet personal, Flag first, @Nullable Flag second) {
        var islandRole = d.roles.get(role);
        if (islandRole == null) return first;
        var local = access == null || member == null ? EMPTY : access.members.getOrDefault(member, EMPTY);
        var wr = access == null ? null : access.roles.get(role);
        var bits = wr == null ? EMPTY : wr.bits();
        var template = wr == null ? EMPTY : registry.template(wr.template());
        if (!allows(first, local, bits, template, personal, islandRole.bits())) return first;
        if (second == null) return null;
        if (member == null && second.membersOnly()) return second;
        return allows(second, local, bits, template, personal, islandRole.bits()) ? null : second;
    }

    private boolean allows(Flag f, TriStateBitSet local, TriStateBitSet role, TriStateBitSet template,
                           TriStateBitSet personal, TriStateBitSet islandRole) {
        Value child = resolve(f, local, role, template, personal, islandRole);
        if (child == DENY) return false;
        if (f.parent() == NO_PARENT) return child == ALLOW;
        return TriStateBitSet.allows(child, resolve(byId[f.parent()], local, role, template, personal, islandRole));
    }

    private Value resolve(Flag f, TriStateBitSet local, TriStateBitSet role, TriStateBitSet template,
                          TriStateBitSet personal, TriStateBitSet islandRole) {
        return f.domain() == FlagDomain.ISLAND
                ? TriStateBitSet.resolve(f.id(), global.forced(), personal, islandRole, EMPTY, global.defaults())
                : TriStateBitSet.resolve(f.id(), world.forced(), local, role, template, world.defaults());
    }
}
