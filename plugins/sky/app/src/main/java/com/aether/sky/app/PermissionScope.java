package com.aether.sky.app;

import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.IslandPermissions.Flag;
import com.aether.sky.app.policy.CompiledWorldPolicy;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.domain.TriStateBitSet;
import com.aether.sky.domain.TriStateBitSet.Value;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;
import static com.aether.sky.domain.TriStateBitSet.NO_PARENT;
import static com.aether.sky.domain.TriStateBitSet.Value.ALLOW;
import static com.aether.sky.domain.TriStateBitSet.Value.DENY;
import static com.aether.sky.domain.TriStateBitSet.Value.INHERIT;

/** World-scoped editor and explanation context pairing world-domain and island-domain bitsets for one target. */
final class PermissionScope {

    record Result(boolean allowed, String source, String parent, String conflict, boolean readOnly, FlagDomain domain) {}
    record Layers(TriStateBitSet personal, TriStateBitSet role, TriStateBitSet template, String templateName) {}

    private final IslandPermissions flags;
    private final String worldKey;
    private final String target;
    private final TargetScope kind;
    private final boolean locked;
    private final @Nullable UUID member;
    private final Layers worldLayers;
    private final Layers islandLayers;

    PermissionScope(
            IslandPermissions flags, String worldKey, String target, TargetScope kind,
            boolean locked, @Nullable UUID member, Layers worldLayers, Layers islandLayers
    ) {
        if (worldKey.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
        this.flags = flags;
        this.worldKey = worldKey;
        this.target = target;
        this.kind = kind;
        this.locked = locked;
        this.member = member;
        this.worldLayers = worldLayers;
        this.islandLayers = islandLayers;
    }

    static PermissionScope of(IslandPermissions flags, IslandData d, String worldKey, String target) {
        if (worldKey.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
        IslandData.WorldAccess wa = d.world(worldKey);
        if ("rule".equals(target)) return ofVisitorOrRule(flags, d, wa, worldKey, target, TargetScope.RULE);
        if ("visitor".equals(target)) return ofVisitorOrRule(flags, d, wa, worldKey, target, TargetScope.VISITOR);
        return ofRoleOrMember(flags, d, wa, worldKey, target);
    }

    private static PermissionScope ofVisitorOrRule(
            IslandPermissions flags, IslandData d, IslandData.@Nullable WorldAccess wa,
            String worldKey, String target, TargetScope kind
    ) {
        boolean visitor = kind == TargetScope.VISITOR;
        CompiledWorldPolicy wp = flags.worldPolicy(worldKey);
        boolean worldLocked = visitor && d.lockedIn(worldKey, flags);
        TriStateBitSet bits;
        if (wa != null) {
            bits = visitor ? wa.visitors : wa.rules;
        } else {
            bits = visitor ? Objects.requireNonNull(wp.preset(wp.seed().defaultPreset())).visitors() : wp.seed().initialRules();
        }
        Layers layers = new Layers(EMPTY, bits, EMPTY, "");
        return new PermissionScope(flags, worldKey, target, kind, worldLocked, null, layers, new Layers(EMPTY, EMPTY, EMPTY, ""));
    }

    private static PermissionScope ofRoleOrMember(
            IslandPermissions flags, IslandData d, IslandData.@Nullable WorldAccess wa,
            String worldKey, String target
    ) {
        if (d.roles.containsKey(target)) {
            return buildMemberScope(flags, d.roles.get(target), wa, worldKey, target, TargetScope.ROLE, target, null, EMPTY, EMPTY);
        }
        UUID memberId = parseMemberUuid(target);
        var m = d.members.get(memberId);
        if (m == null || d.owner.equals(memberId)) throw new SkyProblem("errors.member");
        IslandData.Role islandRole = d.roles.get(m.role());
        if (islandRole == null) throw new SkyProblem("errors.unknown-role");
        TriStateBitSet worldPersonal = wa != null ? wa.members.getOrDefault(memberId, EMPTY) : EMPTY;
        return buildMemberScope(flags, islandRole, wa, worldKey, target, TargetScope.MEMBER, m.role(), memberId, worldPersonal, m.bits());
    }

    private static UUID parseMemberUuid(String target) {
        try {
            return UUID.fromString(target);
        } catch (IllegalArgumentException invalid) {
            throw new SkyProblem("errors.unknown-role");
        }
    }

    private static PermissionScope buildMemberScope(
            IslandPermissions flags, IslandData.Role islandRole, IslandData.@Nullable WorldAccess wa,
            String worldKey, String target, TargetScope kind, String roleKey, @Nullable UUID memberId,
            TriStateBitSet worldPersonal, TriStateBitSet islandPersonal
    ) {
        IslandData.WorldRole wr = wa == null ? null : wa.roles.get(roleKey);
        TriStateBitSet wRoleBits = wr != null ? wr.bits() : EMPTY;
        String wTplId = wr != null ? wr.template() : null;
        Layers wLayers = new Layers(worldPersonal, wRoleBits, flags.template(wTplId), shortName(wTplId));
        Layers iLayers = new Layers(islandPersonal, islandRole.bits(), EMPTY, "");
        return new PermissionScope(flags, worldKey, target, kind, false, memberId, wLayers, iLayers);
    }

    private static String shortName(@Nullable String templateId) {
        return templateId == null ? "" : templateId.substring(templateId.indexOf('/') + 1);
    }

    String target() { return target; }
    TargetScope kind() { return kind; }
    String worldKey() { return worldKey; }
    @Nullable UUID member() { return member; }
    Layers worldLayers() { return worldLayers; }
    Layers islandLayers() { return islandLayers; }

    TriStateBitSet localFor(FlagDomain domain) {
        Layers layers = domain == FlagDomain.ISLAND ? islandLayers : worldLayers;
        return member == null ? layers.role() : layers.personal();
    }

    Value localValue(String key) {
        Flag f = flags.requireFlag(key);
        return localFor(f.domain()).value(f.id());
    }

    boolean matchesLocal(PermissionScope other) {
        return localFor(FlagDomain.WORLD).equals(other.localFor(FlagDomain.WORLD))
                && localFor(FlagDomain.ISLAND).equals(other.localFor(FlagDomain.ISLAND));
    }

    PermissionScope withFlag(String key, Value state) {
        Flag f = flags.requireFlag(key);
        if (f.domain() == FlagDomain.ISLAND) {
            return withLocal(localFor(FlagDomain.WORLD), localFor(FlagDomain.ISLAND).with(f.id(), state));
        }
        return withLocal(localFor(FlagDomain.WORLD).with(f.id(), state), localFor(FlagDomain.ISLAND));
    }

    PermissionScope withLocal(TriStateBitSet nextWorldLocal, TriStateBitSet nextIslandLocal) {
        Layers nextW = member == null
                ? new Layers(worldLayers.personal(), nextWorldLocal, worldLayers.template(), worldLayers.templateName())
                : new Layers(nextWorldLocal, worldLayers.role(), worldLayers.template(), worldLayers.templateName());
        Layers nextI = member == null
                ? new Layers(islandLayers.personal(), nextIslandLocal, EMPTY, "")
                : new Layers(nextIslandLocal, islandLayers.role(), EMPTY, "");
        return new PermissionScope(flags, worldKey, target, kind, locked, member, nextW, nextI);
    }

    void store(IslandData d) {
        TriStateBitSet wLocal = localFor(FlagDomain.WORLD);
        TriStateBitSet iLocal = localFor(FlagDomain.ISLAND);
        IslandData.WorldAccess wa = d.ensureWorld(worldKey, flags);
        if (kind == TargetScope.VISITOR) {
            wa.visitors = flags.filterDomain(wLocal, FlagDomain.WORLD);
            return;
        }
        if (kind == TargetScope.RULE) {
            wa.rules = flags.filterDomain(wLocal, FlagDomain.WORLD);
            return;
        }
        if (member != null) {
            var existing = d.members.get(member);
            if (existing == null) throw new SkyProblem("errors.member");
            d.members.put(member, new IslandData.Member(existing.role(), flags.filterDomain(iLocal, FlagDomain.ISLAND)));
            TriStateBitSet worldOnly = flags.filterDomain(wLocal, FlagDomain.WORLD);
            if (worldOnly.equals(EMPTY)) wa.members.remove(member);
            else wa.members.put(member, worldOnly);
            return;
        }
        var oldRole = d.roles.get(target);
        if (oldRole == null) throw new SkyProblem("errors.unknown-role");
        d.roles.put(target, new IslandData.Role(oldRole.priority(), flags.filterDomain(iLocal, FlagDomain.ISLAND)));
        IslandData.WorldRole oldWr = wa.roles.get(target);
        wa.roles.put(target, new IslandData.WorldRole(
                flags.filterDomain(wLocal, FlagDomain.WORLD), oldWr == null ? null : oldWr.template()));
    }

    Result explain(String key) {
        Flag f = flags.requireFlag(key);
        boolean readOnly = flags.readOnly(worldKey, kind, key);
        if (kind == TargetScope.RULE) return explainRule(f, readOnly);
        return explainAccess(f, readOnly);
    }

    private Result explainAccess(Flag f, boolean readOnly) {
        if (flags.isServerDenied(worldKey, f)) return explainServerDenied(f);
        if (locked) return new Result(false, "lock", "", "lock", readOnly, f.domain());
        Flag parent = f.parent() == NO_PARENT ? null : flags.flag(f.parentKey());
        Value g = parent == null ? INHERIT : resolve(parent);
        Value child = resolve(f);
        boolean inherited = g == DENY || (child == INHERIT && g != INHERIT);
        Flag winner = inherited && parent != null ? parent : f;
        return new Result(TriStateBitSet.allows(child, g), sourceOf(winner),
                inherited ? f.parentKey() : "", conflictOf(f, g), readOnly, f.domain());
    }

    private Result explainServerDenied(Flag f) {
        boolean parentForced = flags.policyFor(worldKey, f).forced().value(f.id()) != DENY && f.parent() != NO_PARENT;
        return new Result(false, "server", parentForced ? f.parentKey() : "", "server", true, f.domain());
    }

    private String conflictOf(Flag f, Value groupValue) {
        if (groupValue == DENY) return f.parentKey();
        return flags.policyFor(worldKey, f).forced().value(f.id()) != INHERIT ? "server" : "";
    }

    private Result explainRule(Flag f, boolean readOnly) {
        CompiledWorldPolicy wp = flags.worldPolicy(worldKey);
        Value forced = wp.forced().value(f.id());
        if (forced != INHERIT) {
            return new Result(forced == ALLOW, "server", "", forced == DENY ? "server" : "", true, FlagDomain.WORLD);
        }
        Value local = worldLayers.role().value(f.id());
        if (local != INHERIT) return new Result(local == ALLOW, "rule", "", "", readOnly, FlagDomain.WORLD);
        Value def = wp.defaults().value(f.id());
        if (def != INHERIT) return new Result(def == ALLOW, "server-default", "", "", readOnly, FlagDomain.WORLD);
        return new Result(false, "rule", "", "", readOnly, FlagDomain.WORLD);
    }

    private Value resolve(Flag f) {
        CompiledWorldPolicy wp = flags.policyFor(worldKey, f);
        Layers layers = layersOf(f);
        return TriStateBitSet.resolve(f.id(), wp.forced(), layers.personal(), layers.role(), layers.template(), wp.defaults());
    }

    private String sourceOf(Flag f) {
        CompiledWorldPolicy wp = flags.policyFor(worldKey, f);
        if (wp.forced().value(f.id()) != INHERIT) return "server";
        Layers layers = layersOf(f);
        if (layers.personal().value(f.id()) != INHERIT) return "personal";
        if (layers.role().value(f.id()) != INHERIT) return kind == TargetScope.VISITOR ? "visitor" : "role";
        if (layers.template().value(f.id()) != INHERIT) return "template";
        return wp.defaults().value(f.id()) != INHERIT ? "server-default" : "default";
    }

    private Layers layersOf(Flag f) {
        return f.domain() == FlagDomain.ISLAND ? islandLayers : worldLayers;
    }

    String origin(SkyRuntime sky, Player p, Result result) {
        String tpl = result.domain() == FlagDomain.ISLAND ? "" : worldLayers.templateName();
        String src = sky.text(p, "access.from-" + result.source(), tpl);
        return result.parent().isEmpty() ? src : sky.text(p, "access.parent", sky.flagLabel(p, result.parent()), src);
    }

    String title(SkyRuntime sky, Player p) {
        return member == null ? sky.roleName(p, target) : sky.team.playerName(member);
    }
}
