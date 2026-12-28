package com.aether.sky.app.permission;

import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.ActionTargetClassifier.Key;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.app.policy.CompiledWorldPolicy;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.domain.TriStateBitSet.Value;
import com.aether.sky.domain.TriStateBitSet;
import org.jspecify.annotations.Nullable;

import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static com.aether.sky.domain.TriStateBitSet.NO_PARENT;
import static com.aether.sky.domain.TriStateBitSet.Value.ALLOW;
import static com.aether.sky.domain.TriStateBitSet.Value.DENY;

/** Bound once per configured world. A decision never re-reads the live policy. */
public final class IslandPolicy {
    /** Ordered flags and their group headings for one editor scope in this policy. */
    public record VisibleFlags(List<Flag> flags, List<String> groups) {}

    private final EnumMap<TargetScope, VisibleFlags> visible = new EnumMap<>(TargetScope.class);
    private final CompiledWorldPolicy global;
    private final CompiledWorldPolicy world;
    private final @Nullable Flag[] byId;
    private final ActionTargetClassifier classifier;
    private final boolean[] veto;
    private final CompiledPermissions owner;
    private final @Nullable Rule[] rules;
    private final @Nullable Rule[] fixed;

    IslandPolicy(CompiledWorldPolicy global, CompiledWorldPolicy world,
                 @Nullable Flag[] byId, List<Flag> ordered, ActionTargetClassifier classifier) {
        this.global = global;
        this.world = world;
        this.byId = byId;
        this.classifier = classifier;
        veto = new boolean[byId.length];
        rules = new Rule[byId.length];
        for (var f : byId) {
            if (f == null) continue;
            veto[f.id()] = forcedOff(f) || f.parent() != NO_PARENT && forcedOff(byId[f.parent()]);
            if (f.rule()) rules[f.id()] = Rule.compile(world, f, veto[f.id()]);
        }
        fixed = new Rule[Key.values().length];
        for (var key : Key.values()) fixed[key.ordinal()] = rules[classifier.fixed(key).primary().id()];
        var maximum = new java.util.BitSet();
        for (var f : ordered) {
            if (!f.rule() && !serverDenied(f)) maximum.set(f.id());
        }
        owner = new CompiledPermissions(maximum, byId.length + CompiledPermissions.SLOTS, 1, classifier);
        for (var scope : TargetScope.values()) {
            var flags = ordered.stream().filter(f -> visible(scope, f)).toList();
            var groups = new HashSet<String>();
            for (var f : flags) groups.add(f.groupKey());
            var keys = ordered.stream().map(Flag::key).filter(groups::contains).toList();
            visible.put(scope, new VisibleFlags(flags, keys));
        }
    }

    public CompiledWorldPolicy world() { return world; }
    ActionTargetClassifier baseClassifier() { return classifier; }
    public ActionTargetClassifier classifier() { return classifier.current; }

    CompiledWorldPolicy settings(Flag f) { return f.domain() == FlagDomain.ISLAND ? global : world; }
    @Nullable Flag parent(Flag f) { return f.parent() == NO_PARENT ? null : byId[f.parent()]; }

    public VisibleFlags visible(TargetScope scope) { return visible.get(scope); }

    public boolean editable(TargetScope scope, Flag f) {
        return visible(scope, f) && !readOnly(scope, f);
    }

    public boolean readOnly(TargetScope scope, Flag f) {
        return serverDenied(f) || settings(f).isReadOnly(scope, f.key(), f.id());
    }

    public boolean visible(TargetScope scope, Flag f) {
        if (f.rule() != (scope == TargetScope.RULE) || "environment".equals(f.key())) return false;
        if (scope == TargetScope.VISITOR && (f.domain() == FlagDomain.ISLAND
                || "team".equals(f.groupKey()) || "manage".equals(f.groupKey()))) return false;
        return settings(f).isVisible(scope, f.key());
    }

    private boolean forcedOff(Flag f) {
        return settings(f).forced().value(f.id()) == DENY;
    }

    public boolean serverDenied(Flag f) { return veto[f.id()]; }

    public CompiledPermissions owner() { return owner; }

    /** Compiled precedence for a single world rule. */
    public record Rule(int id, Value forced, boolean fallback, boolean seed) {
        static Rule compile(CompiledWorldPolicy world, Flag flag, boolean veto) {
            int id = flag.id();
            Value forced = veto ? DENY : world.forced().value(id);
            boolean fallback = world.defaults().value(id) == ALLOW;
            Value initial = world.seed().initialRules().value(id);
            return new Rule(id, forced, fallback, initial == Value.INHERIT ? fallback : initial == ALLOW);
        }

        public boolean allows(@Nullable TriStateBitSet rules) {
            if (forced != Value.INHERIT) return forced == ALLOW;
            if (rules == null) return seed;
            var value = rules.value(id);
            return value == Value.INHERIT ? fallback : value == ALLOW;
        }

        public boolean allows(IslandAccessSnapshot access, int index) {
            return access.rule(index, id);
        }
    }

    public Rule rule(Key key) { return Objects.requireNonNull(fixed[key.ordinal()]); }
    public Rule rule(Flag flag) { return Objects.requireNonNull(rules[flag.id()]); }

    public boolean rule(IslandData.@Nullable WorldAccess access, Flag f) {
        return rule(f).allows(access == null ? null : access.rules());
    }

    /** Transactional checks operate on the edited revision before publication. */
    public @Nullable Flag denied(IslandData data, @Nullable String key, UUID actor,
                                 Flag first, @Nullable Flag second) {
        var access = key == null ? null : data.world(key);
        if (first.rule()) return rule(access, first) && data.mayEnter(access, world.defaultLocked(), actor) ? null : first;
        if (data.bans().contains(actor)) return first;
        if (data.owner().equals(actor)) return owner.denied(0, first, second);
        var member = data.members().get(actor);
        var source = PermissionCompiler.subject(data, key, actor, member, this);
        if (!source.allows(this, first)) return first;
        return second == null || source.allows(this, second) ? null : second;
    }
}
