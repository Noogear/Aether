package com.aether.sky.app;

import com.aether.sky.app.storage.IslandBinary;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.api.SkyProblem;
import com.aether.core.db.SqlSession;
import com.aether.sky.domain.TriStateBitSet;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.aether.sky.domain.TriStateBitSet.Value.*;

final class IslandPermissions {
    private record Flag(int id, int parent, boolean rule, boolean membersOnly) {}
    private final Set<String> memberFlags = ConcurrentHashMap.newKeySet();
    private final Set<String> memberDefaults = ConcurrentHashMap.newKeySet();
    private final Map<String, String> pending = new LinkedHashMap<>();
    private boolean templatesLoaded;
    private final Map<String, Flag> flags = new ConcurrentHashMap<>();
    private final Map<String, TriStateBitSet> templates = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> names = new java.util.HashMap<>();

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

    synchronized void register(String key, String parent) {
        if (!key.matches("[a-z0-9_:-]{1,128}")) throw new IllegalArgumentException(key);
        String existing = pending.putIfAbsent(key, parent);
        if (existing != null && !existing.equals(parent)) throw new IllegalStateException("Permission conflict: " + key);
    }

    synchronized void persist(SkySchema t, SqlSession s) {
        var ids = new it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<String>();
        s.forEachRow("SELECT key_str,id,parent_key FROM " + t.permissions, SqlSession.ParamBinder.NONE, row -> {
            String key = row.getString(1);
            String parent = pending.get(key);
            if (parent != null && !parent.equals(row.getString(3))) throw new IllegalStateException("Permission parent changed: " + key);
            ids.put(key, row.getInt(2));
        });
        int next = ids.values().intStream().max().orElse(-1) + 1;
        for (String key : pending.keySet()) {
            if (ids.containsKey(key)) continue;
            int id = next++;
            if (id > 65535) throw new IllegalStateException("Permission registry full");
            String kind = "environment".equals(pending.get(key)) ? "rule" : "permission";
            s.update("INSERT INTO " + t.permissions + "(kind,key_str,parent_key,id) VALUES(?,?,?,?)",
                    p -> p.setString(1, kind).setString(2, key).setString(3, pending.get(key)).setInt(4, id));
            ids.put(key, id);
        }
        pending.forEach((key, parent) -> {
            if (!parent.isEmpty() && !pending.containsKey(parent)) throw new IllegalArgumentException("Missing parent " + parent);
            flags.put(key, new Flag(ids.getInt(key), ids.getOrDefault(parent, -1), parent.equals("environment"), memberFlags.contains(key)));
        });
        if (!templatesLoaded) {
            s.forEachRow("SELECT id,entries_bits FROM " + t.templates, SqlSession.ParamBinder.NONE,
                    r -> templateChanged(r.getString(1), IslandBinary.bits(r.getBytes(2))));
            templatesLoaded = true;
        }
    }

    synchronized void registerMember(String key, String parent, boolean grantedByDefault) {
        register(key, parent);
        memberFlags.add(key);
        if (grantedByDefault) memberDefaults.add(key);
    }

    boolean restricted(String key) { return memberFlags.contains(key); }

    synchronized List<String> keys() { return pending.keySet().stream().filter(flags::containsKey).toList(); }

    synchronized String parent(String key) { return pending.getOrDefault(key, ""); }

    boolean environment(String key) {
        var flag = flags.get(key);
        return flag != null && flag.rule;
    }

    synchronized boolean editable(String scope, String key) {
        String parent = pending.getOrDefault(key, "");
        if (scope.equals("rule")) return parent.equals("environment");
        if (parent.equals("environment") || key.equals("environment")) return false;
        if (!scope.equals("visitor")) return true;
        return !Set.of("team", "manage").contains(parent.isBlank() ? key : parent) && !restricted(key);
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
    }

    void preset(IslandData d, String name) {
        var preset = Preset.valueOf(name.toUpperCase(java.util.Locale.ROOT));
        d.visitors = switch (preset) {
            case PRIVATE -> TriStateBitSet.EMPTY;
            case TOUR -> allow("door", "button");
            case MARKET -> allow("door", "button", "trade", "sign");
            case FRIENDS -> allow("place", "break", "door", "button", "items", "custom", "furniture");
        };
        d.preset = preset.name().toLowerCase(java.util.Locale.ROOT);
        d.locked = preset == Preset.PRIVATE;
        d.rules = allow("pistons", "fluid", "spawn", "visitor_safe", "visitor_keep");
    }

    private enum Preset { PRIVATE, TOUR, MARKET, FRIENDS }

    boolean rule(IslandData data, String key) { return data.rules.value(id(key)) == ALLOW; }

    boolean allowed(IslandData d, UUID player, String key) {
        return denied(d, player, key, null) == null;
    }

    @Nullable String denied(IslandData d, UUID player, String key, @Nullable String also) {
        Flag flag = flags.get(key);
        if (flag == null) return key;
        if (flag.rule) return d.rules.value(flag.id) == ALLOW && d.mayEnter(player) ? null : key;
        if (d.bans.contains(player)) return key;
        if (d.owner.equals(player)) return null;
        var member = d.members.get(player);
        if (member != null) return evaluate(d.roles.get(member.role()), member.bits(), flag, key, also);
        if (flag.membersOnly) return key;
        var grant = d.coops.get(player);
        if (grant != null && grant.expires() > System.currentTimeMillis()) {
            return evaluate(d.roles.get(grant.role()), TriStateBitSet.EMPTY, flag, key, also);
        }
        if (d.locked) return key;
        return check(d.visitors, TriStateBitSet.EMPTY, TriStateBitSet.EMPTY, flag, key, also);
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
        var extra = flags.get(also);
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
        return name == null ? TriStateBitSet.EMPTY : templates.getOrDefault(name, TriStateBitSet.EMPTY);
    }

    synchronized void templateChanged(String key, @Nullable TriStateBitSet value) {
        int split = key.indexOf('/');
        if (split < 1) return;
        String island = key.substring(0, split);
        if (value == null) {
            templates.remove(key);
            var ids = names.get(island);
            if (ids != null && ids.remove(key) && ids.isEmpty()) names.remove(island);
        } else {
            templates.put(key, value);
            names.computeIfAbsent(island, ignored -> new java.util.TreeSet<>()).add(key);
        }
    }

    synchronized List<String> templates(UUID island) {
        return List.copyOf(names.getOrDefault(island.toString(), Set.of()));
    }
}
