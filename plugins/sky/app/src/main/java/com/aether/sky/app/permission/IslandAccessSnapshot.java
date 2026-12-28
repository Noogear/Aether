package com.aether.sky.app.permission;

import com.aether.sky.api.SkyService.TemplateRank;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.app.permission.IslandPermissions.LiveState;
import com.aether.sky.app.permission.PermissionCompiler.Grant;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import org.jspecify.annotations.Nullable;

import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Immutable authorization index retained independently of the full island cache. */
public final class IslandAccessSnapshot {
    private static final Grant BANNED = new Grant(TemplateRank.VISITOR, "visitor", null, 0);
    private final LiveState state;
    private final Set<UUID> members;
    private final Set<UUID> collaborators;
    private final Map<UUID, Grant> subjects;
    private final Grant visitor;
    private final BitSet rules;

    public IslandAccessSnapshot(IslandData data, LiveState state) {
        this.state = state;
        members = Set.copyOf(data.members().keySet());
        collaborators = Set.copyOf(data.coops().keySet());
        rules = state.compiler().rules(data, null, null);
        visitor = state.compiler().visitor(data);
        subjects = bind(data, null);
    }

    private IslandAccessSnapshot(LiveState state, Set<UUID> members, Set<UUID> collaborators, Map<UUID, Grant> subjects, Grant visitor, BitSet rules) {
        this.state = state;
        this.members = members;
        this.collaborators = collaborators;
        this.subjects = subjects;
        this.visitor = visitor;
        this.rules = rules;
    }

    private record Changes(boolean rules, boolean visitors, boolean subjects) {
        static Changes between(LiveState state, IslandData before, IslandData next) {
            boolean rules = false;
            boolean visitors = false;
            boolean subjects = !before.owner().equals(next.owner()) || !before.members().equals(next.members())
                    || !before.coops().equals(next.coops()) || !before.bans().equals(next.bans())
                    || before.templates() != next.templates();
            for (var key : state.dimensions()) {
                var old = before.world(key);
                var current = next.world(key);
                if (old == current) continue;
                if (old == null || current == null) return new Changes(true, true, true);
                boolean lock = old.locked() != current.locked();
                rules |= lock || !old.rules().equals(current.rules());
                visitors |= lock || !old.visitors().equals(current.visitors());
                subjects |= !old.members().equals(current.members());
            }
            return new Changes(rules, visitors, subjects);
        }
    }

    IslandAccessSnapshot revise(IslandData before, IslandData next) {
        var changes = Changes.between(state, before, next);
        var nextRules = changes.rules ? state.compiler().rules(next, before, rules) : rules;
        var nextVisitor = changes.visitors ? state.compiler().visitor(next) : visitor;
        var nextSubjects = changes.subjects ? bind(next, before) : subjects;
        if (nextRules == rules && nextVisitor == visitor && nextSubjects == subjects) return this;
        var nextMembers = changes.subjects && !members.equals(next.members().keySet()) ? Set.copyOf(next.members().keySet()) : members;
        var nextCoops = changes.subjects && !collaborators.equals(next.coops().keySet()) ? Set.copyOf(next.coops().keySet()) : collaborators;
        return new IslandAccessSnapshot(state, nextMembers, nextCoops, nextSubjects, nextVisitor, nextRules);
    }

    private Map<UUID, Grant> bind(IslandData data, @Nullable IslandData before) {
        var compiler = state.compiler();
        var grants = HashMap.<UUID, Grant>newHashMap(data.members().size() + data.coops().size() + data.bans().size());
        grants.put(data.owner(), compiler.owner());
        data.members().forEach((id, member) -> {
            if (id.equals(data.owner())) return;
            String key = member.template();
            boolean unchanged = before != null && member.equals(before.members().get(id))
                    && data.requireTemplate(key).equals(before.templates().get(key)) && sameOverrides(id, data, before);
            grants.put(id, unchanged ? subjects.get(id) : compiler.member(data, key, id));
        });
        data.coops().forEach((id, coop) -> {
            String key = coop.template();
            boolean unchanged = before != null && coop.equals(before.coops().get(id))
                    && data.requireTemplate(key).equals(before.templates().get(key));
            grants.put(id, unchanged ? subjects.get(id) : compiler.temporary(data, coop));
        });
        data.bans().forEach(id -> grants.put(id, BANNED));
        return before != null && grants.equals(subjects) ? subjects : Map.copyOf(grants);
    }

    private boolean sameOverrides(UUID id, IslandData data, IslandData before) {
        for (var key : state.dimensions()) {
            var old = before.world(key);
            var next = data.world(key);
            if (!Objects.equals(old == null ? null : old.members().get(id), next == null ? null : next.members().get(id))) return false;
        }
        return true;
    }

    private Grant grant(UUID id) {
        Grant value = subjects.get(id);
        if (value == null || value.expires() != 0 && value.expires() <= System.currentTimeMillis()) return visitor;
        return value;
    }

    public IslandPolicy policy(int index) { return state.policy(index); }
    public Set<UUID> members() { return members; }
    public Set<UUID> collaborators() { return collaborators; }
    public TemplateRank rank(UUID actor) { return grant(actor).rank(); }
    public String name(UUID actor) { return grant(actor).name(); }
    public boolean banned(UUID actor) { return subjects.get(actor) == BANNED; }
    public boolean rule(int index, int id) { return rules.get(index * (state.size() + 1) + 1 + id); }
    public boolean locked(int index) { return rules.get(index * (state.size() + 1)); }

    public boolean visitor(UUID id) {
        var g = grant(id);
        return g == visitor || g == BANNED;
    }

    /** Uses one live grant for both rank and rights, including the expiration check. */
    public @Nullable TemplateRank authorizedRank(UUID actor, String key, boolean includeCoop) {
        var subject = grant(actor);
        if (subject == visitor || subject == BANNED || !includeCoop && !members.contains(actor)) return null;
        var flag = state.flags().get(key);
        var rights = subject.rights();
        return flag != null && flag.domain() == FlagDomain.ISLAND && rights != null && rights.denied(0, flag, null) == null
                ? subject.rank() : null;
    }

    public boolean mayEnter(int index, UUID actor) {
        var g = grant(actor);
        return g != BANNED && (g != visitor || !locked(index));
    }

    /** Null means the visitor destination is needed to disambiguate world-specific locks. */
    public @Nullable Boolean uniformEntry(UUID actor) {
        var subject = grant(actor);
        if (subject != visitor) return subject != BANNED;
        boolean closed = locked(0);
        for (int i = 1; i < state.dimensions().size(); i++) {
            if (locked(i) != closed) return null;
        }
        return !closed;
    }

    public @Nullable CompiledPermissions permissions(UUID actor) { return grant(actor).rights(); }

    public @Nullable Flag denied(UUID actor, int index, Flag first, @Nullable Flag second) {
        if (first.rule()) return rule(index, first.id()) && mayEnter(index, actor) ? null : first;
        var permissions = permissions(actor);
        return permissions == null ? first : permissions.denied(index, first, second);
    }

    public boolean allowed(UUID actor, int index, String key) {
        Flag flag = state.flags().get(key);
        return flag != null && denied(actor, index, flag, null) == null;
    }

    public boolean allowedIsland(UUID actor, String key) {
        var flag = state.flags().get(key);
        return flag != null && flag.domain() == FlagDomain.ISLAND && denied(actor, 0, flag, null) == null;
    }

    public boolean allowedBoth(UUID actor, int index, String first, String second) {
        Flag a = state.flags().get(first);
        Flag b = state.flags().get(second);
        return a != null && b != null && !a.rule() && !b.rule() && denied(actor, index, a, b) == null;
    }
}
