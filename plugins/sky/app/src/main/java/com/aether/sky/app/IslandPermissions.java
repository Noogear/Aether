package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.sky.app.policy.ActionTargetClassifier;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.policy.CompiledWorldPolicy;
import com.aether.sky.app.policy.CompiledWorldPolicy.CompiledPreset;
import com.aether.sky.app.policy.CompiledWorldPolicy.CompiledRoleInit;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.TriStateBitSet;
import com.aether.sky.domain.TriStateBitSet.Value;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;
import static com.aether.sky.domain.TriStateBitSet.NO_PARENT;
import static com.aether.sky.domain.TriStateBitSet.Value.ALLOW;
import static com.aether.sky.domain.TriStateBitSet.Value.DENY;

/** Dual-domain, multi-world 5-layer permission registry and evaluation engine. */
final class IslandPermissions {
    static final Set<String> SYSTEM_SCOPES = Set.of("owner", "visitor", "rule");
    static final Set<String> BUILTIN_ROLES = Set.of("member", "manager", "coop");
    static final Set<String> RESERVED_ROLES = Set.of("owner", "visitor", "rule", "member", "manager", "coop");
    private static final Set<String> LOCKED_VISITOR_GROUPS = Set.of("team", "manage");

    record Flag(int id, int parent, String parentKey, boolean rule, boolean membersOnly, FlagDomain domain) {}
    record PolicySnapshot(CompiledWorldPolicy global, Map<String, CompiledWorldPolicy> byWorld) {}

    record PolicyFiles(PermissionPolicyConfig config, ProtectionRuleConfig rules, ActionTargetClassifier classifier) {
        PolicyFiles(PermissionPolicyConfig config, ProtectionRuleConfig rules) {
            this(config, rules, ActionTargetClassifier.compile(rules));
        }
    }

    /** Atomic snapshot of all live permission tables, compiled world policies, and inline custom labels. */
    record LiveState(
            PolicyFiles files, int firstNewId,
            Map<String, Flag> flags,
            @Nullable Flag[] flagsById,
            List<String> orderedKeys,
            PolicySnapshot policy,
            Map<String, Map<String, String>> customLabels
    ) {}

    private final PermissionRegistryStore registry = new PermissionRegistryStore();
    private final Map<String, String> basePending = new LinkedHashMap<>();
    private final Map<String, FlagDomain> baseDomains = new HashMap<>();
    private final Set<String> baseMemberFlags = new HashSet<>();
    private final Set<String> baseMemberDefaults = new HashSet<>();

    private volatile @Nullable PolicyFiles startup;
    private volatile @Nullable LiveState live;

    IslandPermissions() {
        group(FlagDomain.WORLD, "build", "place", "break", "spawner", "beacon", "hopper", "bucket", "custom", "furniture", "farmland");
        group(FlagDomain.WORLD, "interact", "door", "button", "container", "trade", "sign", "egg", "dragon_egg", "vehicle", "redstone");
        group(FlagDomain.WORLD, "entities", "damage_entity", "entity_break", "entity_place", "breed", "leash", "fish");
        group(FlagDomain.WORLD, "items", "pickup", "drop");
        group(FlagDomain.ISLAND, "team", "invite", "kick", "coop", "ban", "role", "expel");
        group(FlagDomain.ISLAND, "manage", "settings", "permissions", "rename", "upgrade", "templates");
        register("sethome", "manage", FlagDomain.WORLD);
        group(FlagDomain.WORLD, "travel", "home", "fly", "portal");
        group(FlagDomain.WORLD, "environment", "pvp", "explosion", "explosion_damage", "fire", "mob_grief", "pistons", "fluid",
                "spawn", "visitor_safe", "visitor_keep", "trample");
    }

    private void group(FlagDomain domain, String parent, String... children) {
        register(parent, "", domain);
        for (String key : children) register(key, parent, domain);
    }

    void register(String key, String parent, FlagDomain domain) {
        if (!key.matches("[a-z0-9_:-]{1,128}")) throw new IllegalArgumentException(key);
        synchronized (basePending) {
            if (live != null) throw new IllegalStateException("Permission registration closed: " + key);
            if (basePending.putIfAbsent(key, parent) != null) throw new IllegalStateException("Permission conflict: " + key);
            baseDomains.putIfAbsent(key, domain);
        }
    }

    void registerMember(String key, String parent, boolean grantedByDefault) {
        synchronized (basePending) {
            register(key, parent, FlagDomain.ISLAND);
            baseMemberFlags.add(key);
            if (grantedByDefault) baseMemberDefaults.add(key);
        }
    }

    void stageStartupPolicy(PolicyFiles files) {
        startup = files;
    }

    void persist(SkySchema t, SqlSession s) {
        PolicyFiles files = startup;
        if (files == null) {
            LiveState current = live;
            files = current == null ? new PolicyFiles(PermissionPolicyConfig.defaults(), ProtectionRuleConfig.standard())
                    : current.files();
        }
        LiveState candidate = preparePolicy(files, t, s);
        PermissionRegistryStore.persistIds(t, s, candidate);
        registry.loadTemplatesOnce(t, s);
        commitState(candidate);
    }

    @Nullable LiveState currentState() { return live; }

    void commitState(LiveState next) {
        live = next;
        startup = null;
    }

    ActionTargetClassifier classifier() {
        var initial = startup;
        return initial != null ? initial.classifier() : requireLive().files().classifier();
    }

    LiveState preparePolicy(PolicyFiles files, SkySchema t, SqlSession s) {
        var config = files.config();
        Map<String, String> snapshot;
        Map<String, FlagDomain> domains;
        Set<String> memberFlags;
        Set<String> memberDefaults;
        synchronized (basePending) {
            snapshot = new LinkedHashMap<>(basePending);
            domains = new HashMap<>(baseDomains);
            memberFlags = new HashSet<>(baseMemberFlags);
            memberDefaults = new HashSet<>(baseMemberDefaults);
        }
        Map<String, Map<String, String>> labels = new HashMap<>();
        for (var spec : config.customFlags().values()) {
            if (snapshot.putIfAbsent(spec.key(), spec.parent()) != null) {
                throw new IllegalArgumentException("Duplicate permission: " + spec.key());
            }
            domains.put(spec.key(), spec.membersOnly() ? FlagDomain.ISLAND : spec.domain());
            if (spec.membersOnly()) memberFlags.add(spec.key());
            if (spec.memberDefault()) memberDefaults.add(spec.key());
            if (!spec.labels().isEmpty()) labels.put(spec.key(), spec.labels());
        }
        var ids = PermissionRegistryStore.readIds(t, s, snapshot, domains);
        int first = PermissionRegistryStore.assignIds(snapshot, ids);
        var built = Map.copyOf(PermissionRegistryStore.buildFlags(snapshot, ids, domains, memberFlags));
        ActionTargetClassifier.validatePermissions(files.rules(),
                key -> built.containsKey(key) && !built.get(key).rule(),
                key -> built.containsKey(key) && built.get(key).rule());
        var global = CompiledWorldPolicy.compile(config.global(), built::containsKey, k -> built.get(k).id(), memberDefaults);
        Map<String, CompiledWorldPolicy> byWorld = new HashMap<>();
        config.worlds().forEach((name, spec) -> byWorld.put(name,
                CompiledWorldPolicy.compile(spec, built::containsKey, k -> built.get(k).id(), memberDefaults)));
        return new LiveState(files, first, built, PermissionRegistryStore.buildById(built),
                List.copyOf(snapshot.keySet()), new PolicySnapshot(global, Map.copyOf(byWorld)), Map.copyOf(labels));
    }

    private LiveState requireLive() { return Objects.requireNonNull(live, "Permissions not initialized"); }

    CompiledWorldPolicy globalPolicy() { return requireLive().policy().global(); }

    CompiledWorldPolicy worldPolicy(String worldKey) {
        if (worldKey.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
        PolicySnapshot snap = requireLive().policy();
        return snap.byWorld().getOrDefault(worldKey, snap.global());
    }

    boolean restricted(String key) {
        Flag f = flag(key);
        return f != null && f.membersOnly;
    }

    List<String> keys() { return requireLive().orderedKeys(); }

    @Nullable Flag flag(String key) {
        LiveState s = live;
        return s == null ? null : s.flags().get(key);
    }

    int id(String key) { return requireFlag(key).id; }

    Flag flagById(int id) {
        @Nullable Flag[] table = requireLive().flagsById();
        if (id < 0 || id >= table.length || table[id] == null) {
            throw new IllegalArgumentException("Unknown permission id: " + id);
        }
        return table[id];
    }

    Flag requireFlag(String key) {
        Flag found = flag(key);
        if (found == null) throw new SkyProblem("errors.flag", key);
        return found;
    }

    boolean isWorldScoped(String key) {
        Flag found = flag(key);
        return found != null && found.domain == FlagDomain.WORLD;
    }

    @Nullable String exactCustomLabel(String key, String locale) {
        LiveState s = live;
        if (s == null) return null;
        Map<String, String> labels = s.customLabels().get(key);
        return labels == null ? null : CompiledWorldPolicy.exact(labels, locale);
    }

    @Nullable String fallbackCustomLabel(String key, String defaultLocale) {
        LiveState s = live;
        if (s == null) return null;
        Map<String, String> labels = s.customLabels().get(key);
        return labels == null ? null : CompiledWorldPolicy.fallback(labels, defaultLocale);
    }

    boolean environment(String key) {
        Flag f = flag(key);
        return f != null && f.rule;
    }

    boolean visible(String worldKey, TargetScope scope, String key) {
        Flag f = flag(key);
        if (f == null || !matchesScopeKind(f, scope, key)) return false;
        return policyFor(worldKey, f).isVisible(scope, key);
    }

    private static boolean matchesScopeKind(Flag f, TargetScope scope, String key) {
        if (scope == TargetScope.RULE) return f.rule;
        if (f.rule || "environment".equals(key)) return false;
        if (scope != TargetScope.VISITOR) return true;
        String group = f.parentKey.isEmpty() ? key : f.parentKey;
        return !LOCKED_VISITOR_GROUPS.contains(group) && !f.membersOnly;
    }

    boolean readOnly(String worldKey, TargetScope scope, String key) {
        Flag f = requireFlag(key);
        return policyFor(worldKey, f).isReadOnly(scope, key, f.id);
    }

    boolean editable(String worldKey, TargetScope scope, String key) {
        return visible(worldKey, scope, key) && !readOnly(worldKey, scope, key);
    }

    void initialize(IslandData d, List<String> worldKeys) {
        if (worldKeys.isEmpty()) throw new IllegalArgumentException("Managed world keys must not be empty");
        LiveState state = requireLive();
        CompiledWorldPolicy global = state.policy().global();
        for (CompiledRoleInit role : global.seed().initialRoles().values()) {
            TriStateBitSet islandBits = PermissionRegistryStore.filterDomain(state.flags(), role.bits(), FlagDomain.ISLAND);
            d.roles.put(role.id(), new IslandData.Role(role.priority(), islandBits));
        }
        d.members.put(d.owner, new IslandData.Member("owner", EMPTY));
        for (String worldKey : worldKeys) d.worlds.put(worldKey, newWorldAccess(worldKey, d.roles));
    }

    IslandData.WorldAccess newWorldAccess(String worldKey, Map<String, IslandData.Role> existingRoles) {
        LiveState state = requireLive();
        CompiledWorldPolicy wp = worldPolicy(worldKey);
        IslandData.WorldAccess wa = new IslandData.WorldAccess();
        for (String roleId : existingRoles.keySet()) {
            CompiledRoleInit seeded = wp.seed().initialRoles().get(roleId);
            TriStateBitSet worldBits = seeded == null ? EMPTY
                    : PermissionRegistryStore.filterDomain(state.flags(), seeded.bits(), FlagDomain.WORLD);
            wa.roles.put(roleId, new IslandData.WorldRole(worldBits, null));
        }
        CompiledPreset def = Objects.requireNonNull(wp.preset(wp.seed().defaultPreset()), "Missing default preset");
        wa.preset = def.id();
        wa.locked = def.locked();
        wa.visitors = def.visitors();
        wa.rules = wp.seed().initialRules();
        return wa;
    }

    void preset(IslandData d, String worldKey, String name) {
        CompiledWorldPolicy wp = worldPolicy(worldKey);
        CompiledPreset chosen = wp.preset(name);
        if (chosen == null) throw new SkyProblem("errors.invalid");
        IslandData.WorldAccess wa = d.ensureWorld(worldKey, this);
        PermissionScope.checkChanges(this, worldKey, TargetScope.VISITOR, FlagDomain.WORLD, wa.visitors, chosen.visitors());
        wa.visitors = chosen.visitors();
        wa.preset = chosen.id();
        wa.locked = chosen.locked();
    }

    boolean rule(IslandData data, String worldKey, @Nullable Flag flag) {
        if (flag == null) return false;
        CompiledWorldPolicy wp = worldPolicy(worldKey);
        IslandData.WorldAccess wa = data.world(worldKey);
        TriStateBitSet rules = wa != null ? wa.rules : wp.seed().initialRules();
        return TriStateBitSet.resolve(flag.id, wp.forced(), EMPTY, rules, EMPTY, wp.defaults()) == ALLOW;
    }

    /** Evaluates an island-wide permission (fails fast if {@code key} is world-scoped). */
    boolean allowedIsland(IslandData data, UUID player, String key) {
        return allowed(data, null, player, key);
    }

    @Nullable String denied(IslandData data, @Nullable String worldKey, UUID player, String key, @Nullable String also) {
        if (!allowed(data, worldKey, player, key)) return key;
        return also != null && !allowed(data, worldKey, player, also) ? also : null;
    }

    boolean allowed(IslandData d, @Nullable String worldKey, UUID player, String key) {
        Flag f = flag(key);
        if (f == null) return false;
        requireWorldFor(f, worldKey, key);
        if (f.rule) return rule(d, Objects.requireNonNull(worldKey), f) && d.mayEnter(worldKey, player, this);
        if (isServerDenied(worldKey, f)) return false;
        if (d.owner.equals(player)) return true;
        if (!d.bans.isEmpty() && d.bans.contains(player)) return false;
        return checkNonOwner(d, worldKey, player, f);
    }

    private static void requireWorldFor(Flag f, @Nullable String worldKey, String key) {
        if (f.domain == FlagDomain.WORLD && (worldKey == null || worldKey.isEmpty())) {
            throw new IllegalArgumentException("World key required for world-scoped permission: " + key);
        }
    }

    boolean isServerDenied(@Nullable String worldKey, String key) {
        Flag f = flag(key);
        return f != null && isServerDenied(worldKey, f);
    }

    boolean isServerDenied(@Nullable String worldKey, Flag f) {
        CompiledWorldPolicy wp = policyFor(worldKey, f);
        if (wp.forced().value(f.id) == DENY) return true;
        if (f.parent == NO_PARENT) return false;
        Flag parent = flag(f.parentKey);
        return parent != null && policyFor(worldKey, parent).forced().value(f.parent) == DENY;
    }

    CompiledWorldPolicy policyFor(@Nullable String worldKey, Flag f) {
        if (f.domain == FlagDomain.ISLAND) return globalPolicy();
        if (worldKey == null || worldKey.isEmpty()) {
            throw new IllegalArgumentException("World key required for world-scoped flag: " + f.id);
        }
        return worldPolicy(worldKey);
    }

    private boolean checkNonOwner(
            IslandData d, @Nullable String worldKey, UUID player, Flag f
    ) {
        IslandData.WorldAccess wa = worldKey == null || worldKey.isEmpty() ? null : d.world(worldKey);
        var member = d.members.get(player);
        if (member != null) return evaluateMember(d, wa, worldKey, player, member.role(), member.bits(), f);
        if (f.membersOnly) return false;
        if (!d.coops.isEmpty()) {
            var grant = d.coops.get(player);
            if (grant != null && grant.expires() > System.currentTimeMillis()) {
                return evaluateMember(d, wa, worldKey, null, grant.role(), EMPTY, f);
            }
        }
        if (f.domain == FlagDomain.ISLAND) return false;
        String wk = Objects.requireNonNull(worldKey);
        if (d.lockedIn(wk, this)) return false;
        TriStateBitSet visitorBits = wa != null ? wa.visitors : worldPolicy(wk).preset(worldPolicy(wk).seed().defaultPreset()).visitors();
        return allowsFlag(wk, visitorBits, EMPTY, EMPTY, EMPTY, EMPTY, f);
    }

    private boolean evaluateMember(
            IslandData d, IslandData.@Nullable WorldAccess wa, @Nullable String worldKey,
            @Nullable UUID memberId, String roleKey, TriStateBitSet islandPersonal,
            Flag f
    ) {
        IslandData.Role islandRole = d.roles.get(roleKey);
        if (islandRole == null) return false;
        TriStateBitSet worldPersonal = wa != null && memberId != null ? wa.members.getOrDefault(memberId, EMPTY) : EMPTY;
        IslandData.WorldRole worldRole = wa != null ? wa.roles.get(roleKey) : null;
        TriStateBitSet wrBits = worldRole != null ? worldRole.bits() : EMPTY;
        TriStateBitSet wrTpl = worldRole != null ? template(worldRole.template()) : EMPTY;
        return allowsFlag(worldKey, worldPersonal, wrBits, wrTpl, islandPersonal, islandRole.bits(), f);
    }

    private boolean allowsFlag(
            @Nullable String worldKey, TriStateBitSet wP, TriStateBitSet wR, TriStateBitSet wT,
            TriStateBitSet iP, TriStateBitSet iR, Flag f
    ) {
        Value child = resolveSingle(worldKey, wP, wR, wT, iP, iR, f);
        if (f.parent == NO_PARENT) return child == ALLOW;
        Flag parent = flag(f.parentKey);
        return parent == null ? child == ALLOW : TriStateBitSet.allows(child, resolveSingle(worldKey, wP, wR, wT, iP, iR, parent));
    }

    private Value resolveSingle(
            @Nullable String worldKey, TriStateBitSet wP, TriStateBitSet wR, TriStateBitSet wT,
            TriStateBitSet iP, TriStateBitSet iR, Flag f
    ) {
        CompiledWorldPolicy wp = policyFor(worldKey, f);
        if (f.domain == FlagDomain.ISLAND) {
            return TriStateBitSet.resolve(f.id, wp.forced(), iP, iR, EMPTY, wp.defaults());
        }
        return TriStateBitSet.resolve(f.id, wp.forced(), wP, wR, wT, wp.defaults());
    }

    boolean hasTemplate(String id) { return registry.hasTemplate(id); }
    TriStateBitSet template(@Nullable String name) { return registry.template(name); }
    void templateChanged(String key, @Nullable TriStateBitSet value) { registry.templateChanged(key, value); }
    List<String> templates(UUID island) { return registry.templates(island); }

    TriStateBitSet materializeWorldRole(TriStateBitSet localBits, @Nullable String templateId) {
        return registry.materializeWorldRole(requireLive().flags(), localBits, templateId);
    }

    TriStateBitSet filterDomain(TriStateBitSet bits, FlagDomain domain) {
        return PermissionRegistryStore.filterDomain(requireLive().flags(), bits, domain);
    }
}
