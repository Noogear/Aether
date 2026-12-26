package com.aether.sky.app;

import com.aether.core.db.SqlSession;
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
import static com.aether.sky.domain.TriStateBitSet.Value.INHERIT;

/** Dual-domain, multi-world 5-layer permission registry and evaluation engine. */
final class IslandPermissions {
    static final Set<String> SYSTEM_SCOPES = Set.of("owner", "visitor", "rule");
    static final Set<String> BUILTIN_ROLES = Set.of("member", "manager", "coop");
    static final Set<String> RESERVED_ROLES = Set.of("owner", "visitor", "rule", "member", "manager", "coop");
    private static final Set<String> LOCKED_VISITOR_GROUPS = Set.of("team", "manage");

    record Flag(int id, int parent, String parentKey, boolean rule, boolean membersOnly, FlagDomain domain) {}
    record PolicySnapshot(CompiledWorldPolicy global, Map<String, CompiledWorldPolicy> byWorld) {}

    /** Atomic snapshot of all live permission tables, compiled world policies, and inline custom labels. */
    record LiveState(
            PermissionPolicyConfig config,
            Map<String, Flag> flags,
            @Nullable Flag[] flagsById,
            List<String> orderedKeys,
            PolicySnapshot policy,
            Map<String, Map<String, String>> customLabels
    ) {
        boolean hasFlag(String key) { return flags.containsKey(key); }
    }

    private final PermissionRegistryStore registry = new PermissionRegistryStore();
    private final Map<String, String> basePending = new LinkedHashMap<>();
    private final Map<String, FlagDomain> baseDomains = new HashMap<>();
    private final Set<String> baseMemberFlags = new HashSet<>();
    private final Set<String> baseMemberDefaults = new HashSet<>();

    private volatile PermissionPolicyConfig stagedConfig = PermissionPolicyConfig.defaults();
    private volatile @Nullable LiveState live;
    volatile @Nullable Flag fluidFlag, pistonsFlag, spawnFlag, fireFlag, explosionFlag, explosionDamageFlag;
    volatile @Nullable Flag trampleFlag, mobGriefFlag, visitorSafeFlag, visitorKeepFlag, pvpFlag;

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

    void register(String key, String parent) {
        FlagDomain domain = "team".equals(parent) || "team".equals(key) || "manage".equals(key)
                ? FlagDomain.ISLAND : FlagDomain.WORLD;
        register(key, parent, domain);
    }

    void registerWorld(String key, String parent) { register(key, parent, FlagDomain.WORLD); }

    void register(String key, String parent, FlagDomain domain) {
        if (!key.matches("[a-z0-9_:-]{1,128}")) throw new IllegalArgumentException(key);
        synchronized (basePending) {
            String existing = basePending.putIfAbsent(key, parent);
            if (existing != null && !existing.equals(parent)) throw new IllegalStateException("Permission conflict: " + key);
            baseDomains.putIfAbsent(key, domain);
        }
    }

    void registerMember(String key, String parent, boolean grantedByDefault) {
        register(key, parent, FlagDomain.ISLAND);
        synchronized (basePending) {
            baseMemberFlags.add(key);
            if (grantedByDefault) baseMemberDefaults.add(key);
        }
    }

    /** Records the initial startup policy prior to database persistence. */
    void stageStartupPolicy(PermissionPolicyConfig config) {
        stagedConfig = Objects.requireNonNull(config, "config");
    }

    void persist(SkySchema t, SqlSession s) {
        LiveState built = buildState(stagedConfig, t, s);
        commitState(built);
        registry.loadTemplatesOnce(t, s);
    }

    /** Prepares an atomic candidate {@link LiveState} off-hot-path for two-phase reload. */
    LiveState preparePolicy(PermissionPolicyConfig config, SkySchema t, SqlSession s) {
        return buildState(Objects.requireNonNull(config, "config"), t, s);
    }

    @Nullable LiveState currentState() { return live; }

    /** Atomically publishes a prepared {@link LiveState} (or restores the previous one on rollback). */
    void commitState(LiveState next) {
        stagedConfig = next.config();
        live = next;
        cacheHotFlags(next.flags());
    }

    private LiveState buildState(PermissionPolicyConfig config, SkySchema t, SqlSession s) {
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
        return registry.buildLiveState(config, t, s, snapshot, domains, memberFlags, memberDefaults);
    }

    private LiveState requireLive() { return Objects.requireNonNull(live, "Permissions not initialized"); }

    CompiledWorldPolicy globalPolicy() { return requireLive().policy().global(); }

    CompiledWorldPolicy worldPolicy(String worldKey) {
        if (worldKey.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
        PolicySnapshot snap = requireLive().policy();
        return snap.byWorld().getOrDefault(worldKey, snap.global());
    }

    boolean has(String key) { return live != null && live.flags().containsKey(key); }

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

    String parent(String key) {
        Flag f = flag(key);
        if (f != null) return f.parentKey;
        synchronized (basePending) {
            String queued = basePending.get(key);
            if (queued != null) return queued;
        }
        throw new SkyProblem("errors.flag", key);
    }

    boolean environment(String key) {
        Flag f = flag(key);
        return f != null && f.rule;
    }

    boolean visible(String worldKey, TargetScope scope, String key) {
        Flag f = flag(key);
        if (f == null || !matchesScopeKind(f, scope, key)) return false;
        CompiledWorldPolicy wp = f.domain == FlagDomain.ISLAND ? globalPolicy() : worldPolicy(worldKey);
        return wp.isVisible(scope, key);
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
        CompiledWorldPolicy wp = f.domain == FlagDomain.ISLAND ? globalPolicy() : worldPolicy(worldKey);
        return wp.isReadOnly(scope, key, f.id);
    }

    boolean editable(String worldKey, TargetScope scope, String key) {
        return visible(worldKey, scope, key) && !readOnly(worldKey, scope, key);
    }

    TriStateBitSet allow(String... keys) {
        var bits = EMPTY;
        for (String key : keys) bits = bits.with(id(key), ALLOW);
        return bits;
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
        wa.visitors = chosen.visitors();
        wa.preset = chosen.id();
        wa.locked = chosen.locked();
    }

    private void cacheHotFlags(Map<String, Flag> built) {
        fluidFlag = built.get("fluid");
        pistonsFlag = built.get("pistons");
        spawnFlag = built.get("spawn");
        fireFlag = built.get("fire");
        explosionFlag = built.get("explosion");
        explosionDamageFlag = built.get("explosion_damage");
        trampleFlag = built.get("trample");
        mobGriefFlag = built.get("mob_grief");
        visitorSafeFlag = built.get("visitor_safe");
        visitorKeepFlag = built.get("visitor_keep");
        pvpFlag = built.get("pvp");
    }

    boolean rule(IslandData data, String worldKey, @Nullable Flag flag) {
        if (flag == null) return false;
        CompiledWorldPolicy wp = worldPolicy(worldKey);
        Value forced = wp.forced().value(flag.id);
        if (forced != INHERIT) return forced == ALLOW;
        IslandData.WorldAccess wa = data.world(worldKey);
        TriStateBitSet rules = wa != null ? wa.rules : wp.seed().initialRules();
        Value local = rules.value(flag.id);
        return (local == INHERIT ? wp.defaults().value(flag.id) : local) == ALLOW;
    }

    /** Evaluates an island-wide permission (fails fast if {@code key} is world-scoped). */
    boolean allowedIsland(IslandData d, UUID player, String key) {
        return denied(d, null, player, key, null) == null;
    }

    boolean allowed(IslandData d, @Nullable String worldKey, UUID player, String key) {
        return denied(d, worldKey, player, key, null) == null;
    }

    @Nullable String denied(IslandData d, @Nullable String worldKey, UUID player, String key, @Nullable String also) {
        Flag f = flag(key);
        if (f == null) return key;
        requireWorldFor(f, worldKey, key);
        if (f.rule) return rule(d, Objects.requireNonNull(worldKey), f) && d.mayEnter(worldKey, player, this) ? null : key;
        if (isServerDenied(worldKey, f)) return key;
        if (d.owner.equals(player)) return deniedOwner(worldKey, also);
        if (!d.bans.isEmpty() && d.bans.contains(player)) return key;
        return checkNonOwner(d, worldKey, player, f, key, also);
    }

    private @Nullable String deniedOwner(@Nullable String worldKey, @Nullable String also) {
        if (also == null) return null;
        Flag extra = flag(also);
        if (extra == null) return also;
        requireWorldFor(extra, worldKey, also);
        return isServerDenied(worldKey, extra) ? also : null;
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

    private @Nullable String checkNonOwner(
            IslandData d, @Nullable String worldKey, UUID player, Flag f, String key, @Nullable String also
    ) {
        IslandData.WorldAccess wa = worldKey == null || worldKey.isEmpty() ? null : d.world(worldKey);
        var member = d.members.get(player);
        if (member != null) return evaluateMember(d, wa, worldKey, player, member.role(), member.bits(), f, key, also);
        if (f.membersOnly) return key;
        if (!d.coops.isEmpty()) {
            var grant = d.coops.get(player);
            if (grant != null && grant.expires() > System.currentTimeMillis()) {
                return evaluateMember(d, wa, worldKey, null, grant.role(), EMPTY, f, key, also);
            }
        }
        if (f.domain == FlagDomain.ISLAND) return key;
        String wk = Objects.requireNonNull(worldKey);
        if (d.lockedIn(wk, this)) return key;
        TriStateBitSet visitorBits = wa != null ? wa.visitors : worldPolicy(wk).preset(worldPolicy(wk).seed().defaultPreset()).visitors();
        return check(wk, visitorBits, EMPTY, EMPTY, EMPTY, EMPTY, f, key, also);
    }

    private @Nullable String evaluateMember(
            IslandData d, IslandData.@Nullable WorldAccess wa, @Nullable String worldKey,
            @Nullable UUID memberId, String roleKey, TriStateBitSet islandPersonal,
            Flag f, String key, @Nullable String also
    ) {
        IslandData.Role islandRole = d.roles.get(roleKey);
        if (islandRole == null) return key;
        TriStateBitSet worldPersonal = wa != null && memberId != null ? wa.members.getOrDefault(memberId, EMPTY) : EMPTY;
        IslandData.WorldRole worldRole = wa != null ? wa.roles.get(roleKey) : null;
        TriStateBitSet wrBits = worldRole != null ? worldRole.bits() : EMPTY;
        TriStateBitSet wrTpl = worldRole != null ? template(worldRole.template()) : EMPTY;
        return check(worldKey, worldPersonal, wrBits, wrTpl, islandPersonal, islandRole.bits(), f, key, also);
    }

    private @Nullable String check(
            @Nullable String worldKey, TriStateBitSet wP, TriStateBitSet wR, TriStateBitSet wT,
            TriStateBitSet iP, TriStateBitSet iR, Flag f, String key, @Nullable String also
    ) {
        if (!allowsFlag(worldKey, wP, wR, wT, iP, iR, f)) return key;
        if (also == null) return null;
        Flag extra = flag(also);
        if (extra == null) return also;
        return allowsFlag(worldKey, wP, wR, wT, iP, iR, extra) ? null : also;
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
