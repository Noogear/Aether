package com.aether.sky.app;

import com.aether.core.db.SqlSession;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.TriStateBitSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.aether.sky.domain.TriStateBitSet.Value.ALLOW;
import static com.aether.sky.domain.TriStateBitSet.Value.DENY;

final class IslandPermissions {
    private static final Logger LOG = LoggerFactory.getLogger(IslandPermissions.class);
    record Flag(int id, int parent, String parentKey, boolean rule, boolean membersOnly) {}
    private static final Set<String> LOCKED_VISITOR_GROUPS = Set.of("team", "manage");

    private final Set<String> memberFlags = ConcurrentHashMap.newKeySet();
    private final Set<String> memberDefaults = ConcurrentHashMap.newKeySet();
    private final Map<String, String> pending = new LinkedHashMap<>();
    private final AtomicBoolean templatesLoaded = new AtomicBoolean();
    private volatile Map<String, Flag> flags = Map.of();
    private volatile List<String> orderedKeys = List.of();
    volatile @Nullable Flag fluidFlag, pistonsFlag, spawnFlag, fireFlag, explosionFlag, explosionDamageFlag;
    volatile @Nullable Flag trampleFlag, mobGriefFlag, visitorSafeFlag, visitorKeepFlag, pvpFlag;
    private final Map<String, TriStateBitSet> templates = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> names = new ConcurrentHashMap<>();

    IslandPermissions() {
        group("build", "place", "break", "spawner", "beacon", "hopper", "bucket", "custom", "furniture", "farmland");
        group("interact", "door", "button", "container", "trade", "sign", "egg", "dragon_egg", "vehicle", "redstone");
        group("entities", "damage_entity", "entity_break", "entity_place", "breed", "leash", "fish");
        group("items", "pickup", "drop");
        group("team", "invite", "kick", "coop", "ban", "role", "expel");
        group("manage", "settings", "permissions", "rename", "sethome", "upgrade", "templates");
        group("travel", "home", "fly", "portal");
        group("environment", "pvp", "explosion", "explosion_damage", "fire", "mob_grief", "pistons", "fluid",
                "spawn", "visitor_safe", "visitor_keep", "trample");
    }

    private void group(String parent, String... children) {
        register(parent, "");
        for (String key : children) register(key, parent);
    }

    void register(String key, String parent) {
        if (!key.matches("[a-z0-9_:-]{1,128}")) throw new IllegalArgumentException(key);
        synchronized (pending) {
            String existing = pending.putIfAbsent(key, parent);
            if (existing != null && !existing.equals(parent)) throw new IllegalStateException("Permission conflict: " + key);
        }
    }

    void registerMember(String key, String parent, boolean grantedByDefault) {
        register(key, parent);
        memberFlags.add(key);
        if (grantedByDefault) memberDefaults.add(key);
    }

    /** Executes SQL outside reader locks and swaps immutable flag snapshots atomically. */
    void persist(SkySchema t, SqlSession s) {
        persist(t, s, false);
    }

    /** Executes SQL without holding any monitor lock and optionally migrates reparented flags. */
    void persist(SkySchema t, SqlSession s, boolean autoMigrate) {
        Map<String, String> snapshot;
        synchronized (pending) {
            snapshot = new LinkedHashMap<>(pending);
        }
        var ids = syncIds(t, s, snapshot, autoMigrate);
        Map<String, Flag> built = Collections.unmodifiableMap(buildFlags(snapshot, ids));
        flags = built;
        cacheHotFlags(built);
        orderedKeys = List.copyOf(snapshot.keySet());
        if (templatesLoaded.compareAndSet(false, true)) {
            s.forEachRow("SELECT id,entries_bits FROM " + t.templates, SqlSession.ParamBinder.NONE,
                    r -> templateChanged(r.getString(1), TriStateBitSet.decode(Objects.requireNonNull(r.getBytes(2)))));
        }
    }

    private Object2IntOpenHashMap<String> syncIds(
            SkySchema t, SqlSession s, Map<String, String> snapshot, boolean autoMigrate
    ) {
        var ids = new Object2IntOpenHashMap<String>();
        Map<String, String> reparented = new LinkedHashMap<>();
        s.forEachRow("SELECT key_str,id,parent_key FROM " + t.permissions, SqlSession.ParamBinder.NONE, row -> {
            String key = row.getString(1);
            String parent = snapshot.get(key);
            if (parent != null && !parent.equals(row.getString(3))) {
                if (!autoMigrate) throw new IllegalStateException("Permission parent changed: " + key);
                reparented.put(key, parent);
            }
            ids.put(key, row.getInt(2));
        });
        for (var entry : reparented.entrySet()) {
            String key = entry.getKey();
            String parent = entry.getValue();
            String kind = "environment".equals(parent) ? "rule" : "permission";
            LOG.warn("Migrating permission '{}' parent to '{}' (kind={})", key, parent, kind);
            s.update("UPDATE " + t.permissions + " SET parent_key=?,kind=? WHERE key_str=?",
                    p -> p.setString(1, parent).setString(2, kind).setString(3, key));
        }
        int next = 0;
        for (int id : ids.values()) {
            if (id >= next) next = id + 1;
        }
        for (var entry : snapshot.entrySet()) {
            String key = entry.getKey();
            if (ids.containsKey(key)) continue;
            if (next > 65535) throw new IllegalStateException("Permission registry full");
            int id = next++;
            String parent = entry.getValue();
            String kind = "environment".equals(parent) ? "rule" : "permission";
            s.update("INSERT INTO " + t.permissions + "(kind,key_str,parent_key,id) VALUES(?,?,?,?)",
                    p -> p.setString(1, kind).setString(2, key).setString(3, parent).setInt(4, id));
            ids.put(key, id);
        }
        return ids;
    }

    private Map<String, Flag> buildFlags(Map<String, String> snapshot, Object2IntOpenHashMap<String> ids) {
        Map<String, Flag> nextFlags = new HashMap<>(snapshot.size());
        for (var entry : snapshot.entrySet()) {
            String key = entry.getKey();
            String parent = entry.getValue();
            if (!parent.isEmpty() && !snapshot.containsKey(parent)) {
                throw new IllegalArgumentException("Missing parent " + parent);
            }
            nextFlags.put(key, new Flag(ids.getInt(key),
                    parent.isEmpty() ? TriStateBitSet.NO_PARENT : ids.getInt(parent), parent,
                    "environment".equals(parent), memberFlags.contains(key)));
        }
        return nextFlags;
    }

    boolean restricted(String key) { return memberFlags.contains(key); }
    List<String> keys() { return orderedKeys; }

    String parent(String key) {
        Flag flag = flags.get(key);
        if (flag != null) return flag.parentKey;
        synchronized (pending) {
            String queued = pending.get(key);
            if (queued != null) return queued;
        }
        throw new SkyProblem("errors.flag", key);
    }

    boolean environment(String key) {
        Flag flag = flags.get(key);
        return flag != null && flag.rule;
    }

    boolean editable(String scope, String key) {
        if (!flags.containsKey(key)) return false;
        String parent = parent(key);
        if ("rule".equals(scope)) return "environment".equals(parent);
        if ("environment".equals(parent) || "environment".equals(key)) return false;
        if (!"visitor".equals(scope)) return true;
        return !LOCKED_VISITOR_GROUPS.contains(parent.isEmpty() ? key : parent) && !restricted(key);
    }

    int id(String key) {
        Flag flag = flags.get(key);
        if (flag == null) throw new SkyProblem("errors.flag", key);
        return flag.id;
    }

    TriStateBitSet allow(String... keys) {
        var bits = TriStateBitSet.EMPTY;
        for (String key : keys) bits = bits.with(id(key), ALLOW);
        return bits;
    }

    void initialize(IslandData d) {
        var member = allow("build", "interact", "entities", "items", "travel", "sethome")
                .with(id("spawner"), DENY).with(id("beacon"), DENY).with(id("hopper"), DENY);
        d.roles.put("coop", new IslandData.Role(10, member.with(id("sethome"), DENY).with(id("fly"), DENY), null));
        for (String key : memberDefaults) {
            if (flags.containsKey(key)) member = member.with(id(key), ALLOW);
        }
        d.roles.put("member", new IslandData.Role(100, member, null));
        d.roles.put("manager", new IslandData.Role(500, member.with(id("team"), ALLOW).with(id("settings"), ALLOW), null));
        d.members.put(d.owner, new IslandData.Member("owner", TriStateBitSet.EMPTY));
        preset(d, "private");
        d.rules = allow("pistons", "fluid", "spawn", "visitor_safe", "visitor_keep");
    }

    /** Updates visitor access preset without clobbering customized environment rules. */
    void preset(IslandData d, String name) {
        Preset preset;
        try {
            preset = Preset.valueOf(name.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new SkyProblem("errors.invalid");
        }
        d.visitors = switch (preset) {
            case PRIVATE -> TriStateBitSet.EMPTY;
            case TOUR -> allow("door", "button");
            case MARKET -> allow("door", "button", "trade", "sign");
            case FRIENDS -> allow("place", "break", "door", "button", "items", "custom", "furniture");
        };
        d.preset = preset.name().toLowerCase(Locale.ROOT);
        d.locked = preset == Preset.PRIVATE;
    }

    private enum Preset { PRIVATE, TOUR, MARKET, FRIENDS }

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

    boolean rule(IslandData data, String key) { return data.rules.value(id(key)) == ALLOW; }
    boolean rule(IslandData data, @Nullable Flag flag) { return flag != null && data.rules.value(flag.id) == ALLOW; }

    boolean allowed(IslandData d, UUID player, String key) {
        return denied(d, player, key, null) == null;
    }

    @Nullable String denied(IslandData d, UUID player, String key, @Nullable String also) {
        Flag flag = flags.get(key);
        if (flag == null) return key;
        if (flag.rule) return d.rules.value(flag.id) == ALLOW && d.mayEnter(player) ? null : key;
        if (d.owner.equals(player)) return null;
        if (!d.bans.isEmpty() && d.bans.contains(player)) return key;
        return checkNonOwner(d, player, flag, key, also);
    }

    private @Nullable String checkNonOwner(IslandData d, UUID player, Flag flag, String key, @Nullable String also) {
        var member = d.members.get(player);
        if (member != null) return evaluate(d.roles.get(member.role()), member.bits(), flag, key, also);
        if (flag.membersOnly) return key;
        if (!d.coops.isEmpty()) {
            var grant = d.coops.get(player);
            if (grant != null && grant.expires() > System.currentTimeMillis()) {
                return evaluate(d.roles.get(grant.role()), TriStateBitSet.EMPTY, flag, key, also);
            }
        }
        return d.locked ? key : check(d.visitors, TriStateBitSet.EMPTY, TriStateBitSet.EMPTY, flag, key, also);
    }

    private @Nullable String evaluate(IslandData.@Nullable Role role, TriStateBitSet personal,
                                      Flag flag, String key, @Nullable String also) {
        if (role == null) return key;
        return check(personal, role.bits(), template(role.template()), flag, key, also);
    }

    private @Nullable String check(TriStateBitSet personal, TriStateBitSet role, TriStateBitSet template,
                                   Flag flag, String key, @Nullable String also) {
        if (!TriStateBitSet.allows(flag.id, flag.parent, personal, role, template)) return key;
        if (also == null) return null;
        Flag extra = flags.get(also);
        return extra != null && TriStateBitSet.allows(extra.id, extra.parent, personal, role, template) ? null : also;
    }

    boolean hasTemplate(String id) { return templates.containsKey(id); }

    TriStateBitSet materialize(IslandData.Role role) {
        if (role.template() == null) return role.bits();
        var bits = template(role.template());
        for (Flag flag : flags.values()) {
            var value = role.bits().value(flag.id);
            if (value != TriStateBitSet.Value.INHERIT) bits = bits.with(flag.id, value);
        }
        return bits;
    }

    TriStateBitSet template(@Nullable String name) {
        if (name == null) return TriStateBitSet.EMPTY;
        TriStateBitSet value = templates.get(name);
        if (value == null) {
            LOG.warn("Missing permission template '{}', falling back to EMPTY", name);
            return TriStateBitSet.EMPTY;
        }
        return value;
    }

    void templateChanged(String key, @Nullable TriStateBitSet value) {
        int split = key.indexOf('/');
        if (split < 1) return;
        String island = key.substring(0, split);
        if (value == null) {
            templates.remove(key);
            names.computeIfPresent(island, (k, set) -> {
                set.remove(key);
                return set.isEmpty() ? null : set;
            });
        } else {
            templates.put(key, value);
            names.computeIfAbsent(island, k -> new ConcurrentSkipListSet<>()).add(key);
        }
    }

    List<String> templates(UUID island) {
        Set<String> ids = names.get(island.toString());
        return ids == null ? List.of() : List.copyOf(ids);
    }
}
