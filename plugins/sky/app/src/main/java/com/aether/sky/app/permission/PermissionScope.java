package com.aether.sky.app.permission;

import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.permission.IslandPermissions.Flag;
import com.aether.sky.app.policy.CompiledWorldPolicy;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.domain.TriStateBitSet.Value;
import com.aether.sky.domain.TriStateBitSet;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;
import static com.aether.sky.domain.TriStateBitSet.NO_PARENT;
import static com.aether.sky.domain.TriStateBitSet.Value.ALLOW;
import static com.aether.sky.domain.TriStateBitSet.Value.DENY;
import static com.aether.sky.domain.TriStateBitSet.Value.INHERIT;

/** World-scoped editor and explanation context pairing world-domain and island-domain bitsets for one target. */
public final class PermissionScope {
    public static String requireName(String raw) {
        if (!PermissionTemplate.validName(raw)) throw new SkyProblem("errors.policy-name");
        return raw;
    }

    /** Effective permission and the reason shown to an editor. */
    public record Result(boolean allowed, String source, String parent, String conflict, boolean readOnly, Flag flag) {}
    /** Personal and template values for a single permission domain. */
    public record Layers(TriStateBitSet personal, TriStateBitSet template, String name) {}

    private final IslandPermissions flags;
    private final IslandPolicy policy;
    private final String worldKey;
    private final String target;
    private final TargetScope kind;
    private final boolean locked;
    private final @Nullable UUID member;
    private final Layers worldLayers;
    private final Layers islandLayers;

    public PermissionScope(
            IslandPermissions flags, String worldKey, String target, TargetScope kind,
            boolean locked, @Nullable UUID member, Layers worldLayers, Layers islandLayers
    ) {
        this.flags = flags;
        this.policy = flags.policy(worldKey);
        this.worldKey = worldKey;
        this.target = target;
        this.kind = kind;
        this.locked = locked;
        this.member = member;
        this.worldLayers = worldLayers;
        this.islandLayers = islandLayers;
    }

    public static PermissionScope of(IslandPermissions flags, IslandData d, String worldKey, String target) {
        if (worldKey.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
        IslandData.WorldAccess wa = d.world(worldKey);
        if ("rule".equals(target)) return ofVisitorOrRule(flags, d, wa, worldKey, target, TargetScope.RULE);
        if ("visitor".equals(target)) return ofVisitorOrRule(flags, d, wa, worldKey, target, TargetScope.VISITOR);
        return ofTemplateOrMember(flags, d, wa, worldKey, target);
    }

    private static PermissionScope ofVisitorOrRule(
            IslandPermissions flags, IslandData d, IslandData.@Nullable WorldAccess wa,
            String worldKey, String target, TargetScope kind
    ) {
        boolean visitor = kind == TargetScope.VISITOR;
        CompiledWorldPolicy wp = flags.worldPolicy(worldKey);
        boolean worldLocked = visitor && flags.lockedIn(d, worldKey);
        TriStateBitSet bits;
        if (wa != null) {
            bits = visitor ? wa.visitors() : wa.rules();
        } else {
            bits = visitor ? Objects.requireNonNull(wp.preset(wp.seed().defaultPreset())).visitors() : wp.seed().initialRules();
        }
        Layers layers = new Layers(EMPTY, bits, "");
        return new PermissionScope(flags, worldKey, target, kind, worldLocked, null, layers, new Layers(EMPTY, EMPTY, ""));
    }

    private static PermissionScope ofTemplateOrMember(
            IslandPermissions flags, IslandData d, IslandData.@Nullable WorldAccess wa,
            String worldKey, String target
    ) {
        if (d.templates().containsKey(target)) {
            return buildMemberScope(flags, d.requireTemplate(target), worldKey, target, TargetScope.TEMPLATE, null, EMPTY, EMPTY);
        }
        UUID memberId = parseMemberUuid(target);
        var m = d.members().get(memberId);
        if (m == null || d.owner().equals(memberId)) throw new SkyProblem("errors.member");
        var islandTemplate = d.requireTemplate(m.template());
        TriStateBitSet worldPersonal = wa != null ? wa.members().getOrDefault(memberId, EMPTY) : EMPTY;
        return buildMemberScope(flags, islandTemplate, worldKey, target, TargetScope.MEMBER, memberId, worldPersonal, m.bits());
    }

    private static UUID parseMemberUuid(String target) {
        try {
            return UUID.fromString(target);
        } catch (IllegalArgumentException invalid) {
            throw new SkyProblem("errors.unknown-template");
        }
    }

    private static PermissionScope buildMemberScope(
            IslandPermissions flags, PermissionTemplate islandTemplate,
            String worldKey, String target, TargetScope kind, @Nullable UUID memberId,
            TriStateBitSet worldPersonal, TriStateBitSet islandPersonal
    ) {
        Layers wLayers = new Layers(worldPersonal, islandTemplate.world(worldKey), islandTemplate.name());
        Layers iLayers = new Layers(islandPersonal, islandTemplate.bits(), islandTemplate.name());
        return new PermissionScope(flags, worldKey, target, kind, false, memberId, wLayers, iLayers);
    }

    public String target() { return target; }
    public TargetScope kind() { return kind; }
    public IslandPolicy.VisibleFlags visible() { return policy.visible(kind); }
    public String worldKey() { return worldKey; }
    public @Nullable UUID member() { return member; }
    public Layers worldLayers() { return worldLayers; }

    public TriStateBitSet localFor(FlagDomain domain) {
        Layers layers = domain == FlagDomain.ISLAND ? islandLayers : worldLayers;
        return member == null ? layers.template() : layers.personal();
    }

    public Value localValue(Flag f) {
        return localFor(f.domain()).value(f.id());
    }

    static void checkChanges(IslandPermissions flags, String worldKey, TargetScope kind, FlagDomain domain,
                             TriStateBitSet before, TriStateBitSet after) {
        if (before.equals(after)) return;
        var policy = flags.policy(worldKey);
        for (Flag flag : flags.orderedFlags()) {
            if (domain != flag.domain() || before.value(flag.id()) == after.value(flag.id())) continue;
            if (!policy.editable(kind, flag)) throw new SkyProblem("errors.flag-locked");
        }
    }

    public PermissionScope withFlag(Flag f, Value state) {
        if (f.domain() == FlagDomain.ISLAND) {
            return withLocal(localFor(FlagDomain.WORLD), localFor(FlagDomain.ISLAND).with(f.id(), state));
        }
        return withLocal(localFor(FlagDomain.WORLD).with(f.id(), state), localFor(FlagDomain.ISLAND));
    }

    public PermissionScope withLocal(TriStateBitSet nextWorldLocal, TriStateBitSet nextIslandLocal) {
        Layers nextW = edited(worldLayers, nextWorldLocal);
        Layers nextI = edited(islandLayers, nextIslandLocal);
        return new PermissionScope(flags, worldKey, target, kind, locked, member, nextW, nextI);
    }

    private Layers edited(Layers current, TriStateBitSet value) {
        return member == null ? new Layers(EMPTY, value, current.name()) : new Layers(value, current.template(), current.name());
    }

    public void store(IslandData d) {
        PermissionScope current = of(flags, d, worldKey, target);
        for (FlagDomain domain : FlagDomain.values()) {
            checkChanges(flags, worldKey, kind, domain, current.localFor(domain), localFor(domain));
        }
        TriStateBitSet wLocal = localFor(FlagDomain.WORLD);
        TriStateBitSet iLocal = localFor(FlagDomain.ISLAND);
        IslandData.WorldAccess wa = flags.ensureWorld(d, worldKey);
        if (kind == TargetScope.VISITOR) {
            wa.setVisitors(flags.filterDomain(wLocal, FlagDomain.WORLD));
            return;
        }
        if (kind == TargetScope.RULE) {
            wa.setRules(flags.filterDomain(wLocal, FlagDomain.WORLD));
            return;
        }
        if (member != null) {
            var existing = d.members().get(member);
            if (existing == null) throw new SkyProblem("errors.member");
            d.members().put(member, new IslandData.Member(existing.template(), flags.filterDomain(iLocal, FlagDomain.ISLAND), existing.joinedAt()));
            TriStateBitSet worldOnly = flags.filterDomain(wLocal, FlagDomain.WORLD);
            if (worldOnly.equals(EMPTY)) wa.members().remove(member);
            else wa.members().put(member, worldOnly);
            return;
        }
        var value = d.requireTemplate(target);
        d.putTemplate(target, new PermissionTemplate(value.name(), value.priority(),
                flags.filterDomain(iLocal, FlagDomain.ISLAND), value.worlds())
                .withWorld(worldKey, flags.filterDomain(wLocal, FlagDomain.WORLD)));
    }

    public Result explain(Flag f) {
        var wp = policy.settings(f);
        if (policy.serverDenied(f)) {
            boolean parentForced = wp.forced().value(f.id()) != DENY && f.parent() != NO_PARENT;
            return new Result(false, "server", parentForced ? f.parentKey() : "", "server", true, f);
        }
        boolean readOnly = wp.isReadOnly(kind, f.key(), f.id());
        if (locked) return new Result(false, "lock", "", "lock", readOnly, f);
        var child = source(f, wp);
        Value value = child.value(f.id());
        if (kind == TargetScope.RULE) {
            String origin = origin(f, child, value);
            String conflict = value != ALLOW && "server".equals(origin) ? "server" : "";
            return new Result(value == ALLOW, origin, "", conflict, readOnly, f);
        }
        return explainAccess(f, child, value, readOnly);
    }

    private Result explainAccess(Flag f, TriStateBitSet child, Value value, boolean readOnly) {
        var parent = policy.parent(f);
        if (parent != null) {
            var group = source(parent, policy.settings(parent));
            Value inherited = group.value(parent.id());
            if (inherited == DENY || (value == INHERIT && inherited != INHERIT)) {
                return new Result(TriStateBitSet.allows(value, inherited), origin(parent, group, inherited),
                        parent.key(), inherited == DENY ? parent.key() : "", readOnly, f);
            }
        }
        String conflict = policy.settings(f).forced().value(f.id()) == INHERIT ? "" : "server";
        return new Result(value == ALLOW, origin(f, child, value), "", conflict, readOnly, f);
    }

    private TriStateBitSet source(Flag f, CompiledWorldPolicy wp) {
        Layers layers = layersOf(f);
        return TriStateBitSet.source(f.id(), wp.forced(), layers.personal(), layers.template(), wp.defaults());
    }

    private String origin(Flag f, TriStateBitSet source, Value value) {
        if (value == INHERIT) return "default";
        var wp = policy.settings(f);
        Layers layers = layersOf(f);
        if (source == wp.forced()) return "server";
        if (source == layers.personal()) return "personal";
        if (source == layers.template()) return switch (kind) {
            case VISITOR -> "visitor";
            case RULE -> "rule";
            case MEMBER, TEMPLATE -> "template";
        };
        return "server-default";
    }

    private Layers layersOf(Flag f) {
        return f.domain() == FlagDomain.ISLAND ? islandLayers : worldLayers;
    }
}
