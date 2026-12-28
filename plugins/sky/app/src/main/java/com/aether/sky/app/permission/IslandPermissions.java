package com.aether.sky.app.permission;

import com.aether.core.db.SqlSession;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.island.PermissionTemplate;
import com.aether.sky.app.island.TemplateSet;
import com.aether.sky.app.policy.CompiledWorldPolicy;
import com.aether.sky.app.policy.CompiledWorldPolicy.CompiledPreset;
import com.aether.sky.app.policy.CompiledWorldPolicy.CompiledTemplateInit;
import com.aether.sky.app.policy.PermissionPolicyConfig;
import com.aether.sky.app.policy.PermissionPolicyConfig.FlagDomain;
import com.aether.sky.app.policy.PermissionPolicyConfig.TargetScope;
import com.aether.sky.app.policy.ProtectionRuleConfig;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.TriStateBitSet;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.aether.sky.domain.TriStateBitSet.EMPTY;

/** Publishes the registry and dimension policies used by template compilation. */
public final class IslandPermissions {
    /** Registered flag and its compiled parent and scope. */
    public record Flag(String key, int id, int parent, String parentKey, boolean rule, boolean membersOnly,
                       FlagDomain domain) {
        public String groupKey() { return parentKey.isEmpty() ? key : parentKey; }
    }
    /** Configuration inputs published together on policy reload. */
    public record PolicyFiles(PermissionPolicyConfig config, ProtectionRuleConfig rules) {}

    record WorldPolicies(Map<String, IslandPolicy> named, IslandPolicy[] indexed, List<String> keys) {
        static WorldPolicies compile(Map<String, IslandPolicy> named, List<String> keys, IslandPolicy global) {
            var indexed = keys.stream().map(k -> named.getOrDefault(k, global)).toArray(IslandPolicy[]::new);
            return new WorldPolicies(Map.copyOf(named), indexed, List.copyOf(keys));
        }
    }

    /** Atomic snapshot of all live permission tables, compiled world policies, and inline custom labels. */
    public record LiveState(
            PolicyFiles files, int firstNewId,
            Map<String, Flag> flags,
            @Nullable Flag[] flagsById,
            List<Flag> orderedFlags,
            IslandPolicy global, WorldPolicies byWorld, PermissionCompiler compiler,
            TemplateSet initialTemplates,
            Map<String, Map<String, String>> customLabels
    ) {
        public IslandPolicy policy(int index) { return byWorld.indexed()[index]; }
        public List<String> dimensions() { return byWorld.keys(); }

        int size() { return flagsById.length; }
        public boolean hasNewIds() { return flagsById.length > firstNewId; }

        @Override public @Nullable Flag[] flagsById() { return flagsById.clone(); }

        public IslandPolicy policy(String key) {
            if (key.isEmpty()) throw new IllegalArgumentException("World key must not be blank");
            return byWorld.named().getOrDefault(key, global);
        }
    }

    private final Map<String, String> basePending = new LinkedHashMap<>();
    private final Map<String, FlagDomain> baseDomains = new HashMap<>();
    private final Set<String> baseMemberFlags = new HashSet<>();
    private final Set<String> baseMemberDefaults = new HashSet<>();

    final RuntimeProtectionRules extensions = new RuntimeProtectionRules(this);

    public com.aether.sky.api.ProtectionRuleRegistry rules() { return extensions; }

    private volatile PolicyFiles configured;
    private volatile @Nullable Supplier<LiveState> live;

    private final Supplier<List<String>> dimensions;

    public IslandPermissions(Supplier<List<String>> dimensions, PolicyFiles configured) {
        this.configured = configured;
        this.dimensions = dimensions;
        group(FlagDomain.WORLD, "build", "place", "break", "spawner", "beacon", "hopper", "bucket", "custom", "furniture", "farmland");
        group(FlagDomain.WORLD, "interact", "door", "button", "container", "trade", "sign", "egg", "dragon_egg", "vehicle", "redstone",
                "ender_chest", "sculk_trigger");
        group(FlagDomain.WORLD, "entities", "damage_passive", "damage_hostile", "entity_break", "entity_place", "breed", "leash", "fish");
        group(FlagDomain.WORLD, "items", "pickup", "drop", "projectile_throw", "exp_bottle", "experience_pickup");
        group(FlagDomain.ISLAND, "team", "invite", "kick", "coop", "ban", "assign", "expel");
        group(FlagDomain.ISLAND, "manage", "settings", "permissions", "rename", "upgrade");
        register("sethome", "manage", FlagDomain.WORLD);
        group(FlagDomain.WORLD, "travel", "home", "fly", "portal", "ender_pearl", "chorus_fruit", "elytra_glide");
        group(FlagDomain.WORLD, "environment", "pvp", "explosion", "explosion_damage", "fire", "mob_grief", "pistons",
                "water_flow", "lava_flow", "leaf_decay", "ice_snow_form", "ice_snow_melt", "hunger_loss", "fall_damage", "raid_trigger",
                "spawn", "visitor_safe", "visitor_keep", "trample");
    }

    private void group(FlagDomain domain, String parent, String... children) {
        register(parent, "", domain);
        for (String key : children) register(key, parent, domain);
    }

    public void register(String key, String parent, FlagDomain domain) {
        if (!key.matches("[a-z0-9_:-]{1,128}")) throw new IllegalArgumentException(key);
        synchronized (basePending) {
            if (live != null) throw new IllegalStateException("Permission registration closed: " + key);
            if (basePending.putIfAbsent(key, parent) != null) throw new IllegalStateException("Permission conflict: " + key);
            baseDomains.putIfAbsent(key, domain);
        }
    }

    public void registerIsland(String key, String parent, boolean membersOnly, boolean memberDefault) {
        synchronized (basePending) {
            register(key, parent, FlagDomain.ISLAND);
            if (membersOnly) baseMemberFlags.add(key);
            if (memberDefault) baseMemberDefaults.add(key);
        }
    }

    public void stageStartupPolicy(PolicyFiles files) {
        configured = files;
    }

    public void persist(SkySchema t, SqlSession s) {
        LiveState candidate = preparePolicy(configured, t, s);
        FlagRegistry.persistIds(t, s, candidate);
        extensions.publish(candidate, () -> live = () -> candidate);
    }

    public @Nullable LiveState currentState() {
        var source = live;
        return source == null ? null : source.get();
    }

    void bind(IslandGridDirectory directory) {
        live = directory::policy;
    }

    public void release() {
        var current = currentState();
        if (current != null) configured = current.files();
        live = null;
    }

    public LiveState preparePolicy(PolicyFiles files, SkySchema t, SqlSession s) {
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
        var ids = FlagRegistry.readIds(t, s, snapshot, domains);
        int first = FlagRegistry.assignIds(snapshot, ids);
        var built = FlagRegistry.buildFlags(snapshot, ids, domains, memberFlags);
        var classifier = ActionTargetClassifier.compile(files.rules(), built);
        var byId = FlagRegistry.buildById(built);
        var ordered = List.copyOf(built.values());
        var global = CompiledWorldPolicy.compile(config.global(), built::containsKey, k -> built.get(k).id(), memberDefaults);
        Map<String, IslandPolicy> byWorld = new HashMap<>();
        config.worlds().forEach((name, spec) -> {
            var world = CompiledWorldPolicy.compile(spec, built::containsKey, k -> built.get(k).id(), memberDefaults);
            byWorld.put(name, new IslandPolicy(global, world, byId, ordered, classifier));
        });
        var base = new IslandPolicy(global, global, byId, ordered, classifier);
        var worlds = WorldPolicies.compile(byWorld, dimensions.get(), base);
        var compiler = new PermissionCompiler(worlds, classifier, ordered, byId.length);
        var result = new LiveState(files, first, built, byId, ordered, base, worlds, compiler,
                initialTemplates(built, base, worlds.named(), worlds.keys()), Map.copyOf(labels));
        extensions.bind(result);
        return result;
    }

    public LiveState requireLive() { return Objects.requireNonNull(currentState(), "Permissions not initialized"); }

    public IslandPolicy policy(int index) { return requireLive().policy(index); }
    public IslandPolicy policy(String key) { return requireLive().policy(key); }
    public CompiledWorldPolicy worldPolicy(String key) { return policy(key).world(); }

    public List<Flag> orderedFlags() { return requireLive().orderedFlags(); }

    public @Nullable Flag flag(String key) {
        LiveState s = currentState();
        return s == null ? null : s.flags().get(key);
    }

    public int id(String key) { return requireFlag(key).id; }

    public Flag flagById(int id) {
        @Nullable Flag[] table = requireLive().flagsById;
        if (id < 0 || id >= table.length || table[id] == null) {
            throw new IllegalArgumentException("Unknown permission id: " + id);
        }
        return table[id];
    }

    public Flag requireFlag(String key) {
        Flag found = flag(key);
        if (found == null) throw new SkyProblem("errors.flag", key);
        return found;
    }

    public boolean isWorldScoped(String key) {
        Flag found = flag(key);
        return found != null && found.domain == FlagDomain.WORLD;
    }

    public Map<String, String> customLabels(String key) {
        LiveState s = currentState();
        return s == null ? Map.of() : s.customLabels().getOrDefault(key, Map.of());
    }

    private static TemplateSet initialTemplates(Map<String, Flag> flags, IslandPolicy global,
                                                Map<String, IslandPolicy> named, List<String> keys) {
        var templates = new HashMap<String, PermissionTemplate>();
        for (CompiledTemplateInit seed : global.world().seed().initialTemplates().values()) {
            var bits = FlagRegistry.filterDomain(flags, seed.bits(), FlagDomain.ISLAND);
            var worlds = new HashMap<String, TriStateBitSet>();
            for (String key : keys) {
                var local = named.getOrDefault(key, global).world().seed().initialTemplates().get(seed.id());
                if (local == null) continue;
                var layer = FlagRegistry.filterDomain(flags, local.bits(), FlagDomain.WORLD);
                if (!layer.equals(EMPTY)) worlds.put(key, layer);
            }
            templates.put(seed.id(), new PermissionTemplate(seed.id(), seed.priority(), bits, worlds));
        }
        return new TemplateSet(templates);
    }

    public void initialize(IslandData data, List<String> worldKeys) {
        if (worldKeys.isEmpty()) throw new IllegalArgumentException("Managed world keys must not be empty");
        LiveState state = requireLive();
        data.setTemplates(worldKeys.equals(state.dimensions()) ? state.initialTemplates()
                : initialTemplates(state.flags(), state.global(), state.byWorld().named(), worldKeys));
        data.members().put(data.owner(), new IslandData.Member("owner", EMPTY));
        for (String key : worldKeys) data.worlds().put(key, initialAccess(state.policy(key).world()));
    }

    private static IslandData.WorldAccess initialAccess(CompiledWorldPolicy policy) {
        var def = Objects.requireNonNull(policy.preset(policy.seed().defaultPreset()));
        return new IslandData.WorldAccess(def.id(), def.locked(), def.visitors(), policy.seed().initialRules());
    }

    public IslandData.WorldAccess ensureWorld(IslandData data, String worldKey) {
        var existing = data.world(worldKey);
        if (existing != null) return existing;
        var state = requireLive();
        var wp = state.policy(worldKey).world();
        var created = initialAccess(wp);
        var templates = new HashMap<>(data.templates());
        templates.replaceAll((key, value) -> {
            var seed = wp.seed().initialTemplates().get(key);
            return seed == null ? value : value.withWorld(worldKey,
                    FlagRegistry.filterDomain(state.flags(), seed.bits(), FlagDomain.WORLD));
        });
        data.setTemplates(new TemplateSet(templates));
        data.worlds().put(worldKey, created);
        return created;
    }

    public boolean lockedIn(IslandData data, String worldKey) {
        var local = data.world(worldKey);
        return local == null ? worldPolicy(worldKey).defaultLocked() : local.locked();
    }

    public boolean mayEnter(IslandData data, String worldKey, UUID player) {
        return data.mayEnter(data.world(worldKey), worldPolicy(worldKey).defaultLocked(), player);
    }

    public boolean canUseHome(IslandData data, String key, String worldKey, UUID player, boolean memberTrip, boolean bypass) {
        if (!memberTrip && !key.equals(data.defaultHome(false))) return false;
        if (memberTrip && IslandData.VISIT_HOME.equals(key)) return false;
        if (!data.members().containsKey(player)) return !memberTrip;
        return bypass || allowed(data, worldKey, player, "home");
    }

    public void preset(IslandData d, String worldKey, String name) {
        CompiledWorldPolicy wp = worldPolicy(worldKey);
        CompiledPreset chosen = wp.preset(name);
        if (chosen == null) throw new SkyProblem("errors.invalid");
        IslandData.WorldAccess wa = ensureWorld(d, worldKey);
        PermissionScope.checkChanges(this, worldKey, TargetScope.VISITOR, FlagDomain.WORLD, wa.visitors(), chosen.visitors());
        wa.applyPreset(chosen.id(), chosen.locked(), chosen.visitors());
    }

    public void checkDelegation(IslandData before, IslandData after, UUID actor) {
        if (before.owner().equals(actor)) return;
        var state = requireLive();
        for (String world : state.dimensions()) {
            new PermissionDelegation(state, before, actor, world).edits(before, after);
        }
    }

    public void checkAssignment(IslandData data, UUID actor, @Nullable UUID member, String template) {
        if (data.owner().equals(actor)) return;
        var state = requireLive();
        for (String world : state.dimensions()) {
            new PermissionDelegation(state, data, actor, world).assignment(data, member, template);
        }
    }

    public void setLocked(IslandData data, UUID actor, String world, boolean locked) {
        var access = ensureWorld(data, world);
        if (access.locked() == locked) return;
        if (!locked && !data.owner().equals(actor)) new PermissionDelegation(requireLive(), data, actor, world).opening(data);
        access.setLocked(locked);
    }

    public boolean allowedIsland(IslandData data, UUID player, String key) {
        return allowed(data, null, player, key);
    }

    public boolean allowed(IslandData data, @Nullable String worldKey, UUID player, String key) {
        return allowedAt(data, player, key, worldKey, null);
    }

    public boolean allowedAt(IslandData data, UUID actor, String key, @Nullable String world, @Nullable String source) {
        var state = requireLive();
        Flag flag = state.flags().get(key);
        if (flag == null) return false;
        if (flag.domain == FlagDomain.ISLAND) return state.global().denied(data, null, actor, flag, null) == null;
        if (world == null) throw new IllegalArgumentException("World key required for " + key);
        if (state.policy(world).denied(data, world, actor, flag, null) != null) return false;
        return source == null || source.equals(world)
                || state.policy(source).denied(data, source, actor, flag, null) == null;
    }

    TriStateBitSet filterDomain(TriStateBitSet bits, FlagDomain domain) {
        return FlagRegistry.filterDomain(requireLive().flags(), bits, domain);
    }
}
