package com.aether.sky.app.permission;

import com.aether.sky.api.SkyService.TemplateRank;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.app.permission.IslandPermissions.WorldPolicies;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.domain.TemplateHierarchy;
import com.aether.sky.domain.TriStateBitSet;
import com.aether.sky.domain.TriStateBitSet.Value;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.jspecify.annotations.Nullable;

import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;

/** Compiles the same domain, precedence and parent rules used for in-transaction checks. */
final class PermissionCompiler {
    record Grant(TemplateRank rank, String name, @Nullable CompiledPermissions rights, long expires) {}
    private record Environment(boolean locked, @Nullable TriStateBitSet rules) {}

    // These keys are meaningful only within this policy's ordered dimensions and flag registry.
    private final Cache<List<Inputs>, CompiledPermissions> compiled = Caffeine.newBuilder().maximumSize(512).build();
    private final Cache<List<Environment>, BitSet> environments = Caffeine.newBuilder().maximumSize(256).build();
    private final Cache<CompiledPermissions, CompiledPermissions> rights = Caffeine.newBuilder().maximumSize(512).build();
    private final Cache<Grant, Grant> grants = Caffeine.newBuilder().maximumSize(512).build();
    private final WorldPolicies worlds;
    private final ActionTargetClassifier classifier;
    private final Flag[] permissions;
    private final Flag[] rules;
    private final int size;
    private final Grant owner;

    PermissionCompiler(WorldPolicies worlds, ActionTargetClassifier classifier, List<Flag> ordered, int size) {
        this.worlds = worlds;
        this.classifier = classifier;
        this.size = size;
        permissions = ordered.stream().filter(f -> !f.rule()).toArray(Flag[]::new);
        rules = ordered.stream().filter(Flag::rule).toArray(Flag[]::new);
        var owner = CompiledPermissions.owner(worlds.indexed(), size + CompiledPermissions.SLOTS);
        this.owner = new Grant(new TemplateRank("owner", TemplateHierarchy.OWNER), "owner", owner, 0);
    }

    Grant owner() { return owner; }

    enum Audience { MEMBER, TEMPORARY, VISITOR, LOCKED }

    record Inputs(Audience audience, TriStateBitSet personal, TriStateBitSet island,
                  TriStateBitSet local, TriStateBitSet spatial) {
        boolean allows(IslandPolicy policy, Flag flag) {
            if (audience == Audience.LOCKED || audience != Audience.MEMBER && flag.membersOnly()) return false;
            if (audience == Audience.VISITOR && flag.domain() == FlagDomain.ISLAND) return false;
            Value child = resolve(policy, flag);
            var parent = policy.parent(flag);
            return parent == null ? child == Value.ALLOW : TriStateBitSet.allows(child, resolve(policy, parent));
        }

        private Value resolve(IslandPolicy policy, Flag f) {
            boolean global = f.domain() == FlagDomain.ISLAND;
            var settings = policy.settings(f);
            return TriStateBitSet.resolve(f.id(), settings.forced(), global ? personal : local,
                    global ? island : spatial, settings.defaults());
        }
    }

    static Inputs subject(IslandData data, @Nullable String key, UUID actor,
                          IslandData.@Nullable Member member, IslandPolicy policy) {
        if (member != null) return inputs(data, key, data.requireTemplate(member.template()), actor, false);
        var grant = data.coops().get(actor);
        if (grant != null && grant.expires() > System.currentTimeMillis()) {
            return inputs(data, key, data.requireTemplate(grant.template()), null, true);
        }
        return visitor(key == null ? null : data.world(key), policy);
    }

    private static Inputs visitor(IslandData.@Nullable WorldAccess access, IslandPolicy policy) {
        var wp = policy.world();
        boolean locked = access == null ? wp.defaultLocked() : access.locked();
        var bits = access == null ? Objects.requireNonNull(wp.preset(wp.seed().defaultPreset())).visitors() : access.visitors();
        return new Inputs(locked ? Audience.LOCKED : Audience.VISITOR, EMPTY, EMPTY, bits, EMPTY);
    }

    private static Inputs inputs(IslandData data, @Nullable String key, PermissionTemplate template,
                                 @Nullable UUID actor, boolean temporary) {
        var access = key == null ? null : data.world(key);
        var local = actor == null || access == null ? EMPTY : access.members().getOrDefault(actor, EMPTY);
        var personal = actor == null ? EMPTY : data.members().get(actor).bits();
        return new Inputs(temporary ? Audience.TEMPORARY : Audience.MEMBER, personal, template.bits(),
                local, key == null ? EMPTY : template.world(key));
    }

    Grant visitor(IslandData data) {
        var access = compile(data, null, null, false);
        return grants.get(new Grant(TemplateRank.VISITOR, "visitor", access, 0), Function.identity());
    }

    Grant member(IslandData data, String id, UUID actor) {
        var template = data.requireTemplate(id);
        var access = compile(data, template, actor, false);
        var grant = new Grant(new TemplateRank(id, template.priority()), template.name(), access, 0);
        return grants.get(grant, Function.identity());
    }

    Grant temporary(IslandData data, IslandData.Coop coop) {
        var template = data.requireTemplate(coop.template());
        var access = compile(data, template, null, true);
        return new Grant(new TemplateRank(coop.template(), template.priority()), template.name(), access, coop.expires());
    }

    private CompiledPermissions compile(IslandData data, @Nullable PermissionTemplate template,
                                        @Nullable UUID actor, boolean temporary) {
        Inputs[] layers = new Inputs[worlds.keys().size()];
        for (int i = 0; i < layers.length; i++) {
            String key = worlds.keys().get(i);
            layers[i] = template == null ? visitor(data.world(key), worlds.indexed()[i])
                    : inputs(data, key, template, actor, temporary);
        }
        return compiled.get(List.of(layers), this::project);
    }

    private CompiledPermissions project(List<Inputs> rows) {
        int width = size + CompiledPermissions.SLOTS;
        var bits = new BitSet(width * rows.size());
        for (int index = 0; index < rows.size(); index++) {
            var policy = worlds.indexed()[index];
            Inputs source = rows.get(index);
            for (var f : permissions) {
                if (source.allows(policy, f)) bits.set(index * width + f.id());
            }
        }
        var result = new CompiledPermissions(bits, width, rows.size(), classifier);
        return rights.get(result, Function.identity());
    }

    BitSet rules(IslandData data, @Nullable IslandData previous, @Nullable BitSet existing) {
        Environment[] layers = new Environment[worlds.keys().size()];
        for (int i = 0; i < layers.length; i++) {
            var access = data.world(worlds.keys().get(i));
            layers[i] = access == null ? new Environment(worlds.indexed()[i].world().defaultLocked(), null)
                    : new Environment(access.locked(), access.rules());
        }
        return environments.get(List.of(layers), rows -> compileRules(rows, previous, existing));
    }

    private BitSet compileRules(List<Environment> rows, @Nullable IslandData previous,
                                @Nullable BitSet existing) {
        int width = size + 1;
        var result = existing == null ? new BitSet(rows.size() * width) : (BitSet) existing.clone();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            result.set(i * width, row.locked());
            var old = previous == null ? null : previous.world(worlds.keys().get(i));
            if (old != null && old.rules().equals(row.rules())) continue;
            var policy = worlds.indexed()[i];
            for (var f : rules) {
                if (old != null && row.rules() != null && old.rules().value(f.id()) == row.rules().value(f.id())) continue;
                result.set(i * width + 1 + f.id(), policy.rule(f).allows(row.rules()));
            }
        }
        return result;
    }
}
