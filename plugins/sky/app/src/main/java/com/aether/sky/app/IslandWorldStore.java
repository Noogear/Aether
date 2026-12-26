package com.aether.sky.app;

import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.TriStateBitSet;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Bulk loader and in-place diff-batch writer for per-world island permission tables. */
final class IslandWorldStore {
    private record RoleKey(String world, String role) {}
    private record MemberKey(String world, UUID player) {}

    private IslandWorldStore() {}

    static void loadAll(SqlSession s, SkySchema t, SqlSession.ParamBinder byMode, Map<UUID, IslandData> map) {
        String join = " JOIN " + t.islands + " i ON i.id=c.island_id WHERE i.game_mode=? AND i.status='ACTIVE'";
        s.forEachRow("SELECT c.island_id,c.world_key,c.locked,c.preset_id,c.visitor_bits,c.rule_bits FROM " + t.worldAccess + " c" + join, byMode, r -> {
            IslandData d = map.get(UUID.fromString(r.getString(1)));
            if (d != null) putAccess(d, r, 2);
        });
        s.forEachRow("SELECT c.island_id,c.world_key,c.role_id,c.override_bits,c.template_id FROM " + t.worldRoles + " c" + join, byMode, r -> {
            IslandData d = map.get(UUID.fromString(r.getString(1)));
            if (d != null) putRole(d, r, 2);
        });
        s.forEachRow("SELECT c.island_id,c.world_key,c.player_uuid,c.override_bits FROM " + t.worldMembers + " c" + join, byMode, r -> {
            IslandData d = map.get(UUID.fromString(r.getString(1)));
            if (d != null) putMember(d, r, 2);
        });
    }

    static void loadOne(SqlSession s, SkySchema t, IslandData d) {
        SqlSession.ParamBinder bind = p -> p.setString(1, d.id.toString());
        s.forEachRow("SELECT world_key,locked,preset_id,visitor_bits,rule_bits FROM " + t.worldAccess + " WHERE island_id=?",
                bind, r -> putAccess(d, r, 1));
        s.forEachRow("SELECT world_key,role_id,override_bits,template_id FROM " + t.worldRoles + " WHERE island_id=?",
                bind, r -> putRole(d, r, 1));
        s.forEachRow("SELECT world_key,player_uuid,override_bits FROM " + t.worldMembers + " WHERE island_id=?",
                bind, r -> putMember(d, r, 1));
    }

    static void sync(SqlSession s, SkySchema t, IslandData old, IslandData next) {
        if (sameWorlds(old.worlds, next.worlds)) return;
        String id = next.id.toString();
        syncAccess(s, t, id, old.worlds, next.worlds);
        syncRoles(s, t, id, flattenRoles(old.worlds), flattenRoles(next.worlds));
        syncMembers(s, t, id, flattenMembers(old.worlds), flattenMembers(next.worlds));
    }

    private static boolean sameWorlds(
            Map<String, IslandData.WorldAccess> old, Map<String, IslandData.WorldAccess> next
    ) {
        if (old.size() != next.size()) return false;
        for (var entry : old.entrySet()) {
            IslandData.WorldAccess after = next.get(entry.getKey());
            if (after == null || !entry.getValue().sameContent(after)) return false;
        }
        return true;
    }

    private static void syncAccess(
            SqlSession s, SkySchema t, String id,
            Map<String, IslandData.WorldAccess> old, Map<String, IslandData.WorldAccess> next
    ) {
        List<String> deletes = new ArrayList<>();
        old.forEach((world, wa) -> {
            if (!next.containsKey(world)) deletes.add(world);
        });
        if (!deletes.isEmpty()) {
            s.batch("DELETE FROM " + t.worldAccess + " WHERE island_id=? AND world_key=?", deletes,
                    (p, world) -> p.setString(1, id).setString(2, world));
        }
        List<Map.Entry<String, IslandData.WorldAccess>> updates = new ArrayList<>();
        List<Map.Entry<String, IslandData.WorldAccess>> inserts = new ArrayList<>();
        next.forEach((world, wa) -> {
            IslandData.WorldAccess before = old.get(world);
            if (before == null) inserts.add(Map.entry(world, wa));
            else if (!before.sameHeader(wa)) updates.add(Map.entry(world, wa));
        });
        if (!updates.isEmpty()) {
            s.batch("UPDATE " + t.worldAccess + " SET locked=?,preset_id=?,visitor_bits=?,rule_bits=? WHERE island_id=? AND world_key=?",
                    updates, (p, e) -> p.setInt(1, e.getValue().locked ? 1 : 0).setString(2, e.getValue().preset)
                            .setBytes(3, e.getValue().visitors.encode()).setBytes(4, e.getValue().rules.encode())
                            .setString(5, id).setString(6, e.getKey()));
        }
        if (!inserts.isEmpty()) {
            s.batch("INSERT INTO " + t.worldAccess + "(island_id,world_key,locked,preset_id,visitor_bits,rule_bits) VALUES(?,?,?,?,?,?)",
                    inserts, (p, e) -> p.setString(1, id).setString(2, e.getKey())
                            .setInt(3, e.getValue().locked ? 1 : 0).setString(4, e.getValue().preset)
                            .setBytes(5, e.getValue().visitors.encode()).setBytes(6, e.getValue().rules.encode()));
        }
    }

    private static void syncRoles(
            SqlSession s, SkySchema t, String id,
            Map<RoleKey, IslandData.WorldRole> old, Map<RoleKey, IslandData.WorldRole> next
    ) {
        List<RoleKey> deletes = new ArrayList<>();
        old.forEach((k, v) -> {
            if (!next.containsKey(k)) deletes.add(k);
        });
        if (!deletes.isEmpty()) {
            s.batch("DELETE FROM " + t.worldRoles + " WHERE island_id=? AND world_key=? AND role_id=?", deletes,
                    (p, k) -> p.setString(1, id).setString(2, k.world).setString(3, k.role));
        }
        List<Map.Entry<RoleKey, IslandData.WorldRole>> updates = new ArrayList<>();
        List<Map.Entry<RoleKey, IslandData.WorldRole>> inserts = new ArrayList<>();
        next.forEach((k, v) -> {
            IslandData.WorldRole before = old.get(k);
            if (before == null) inserts.add(Map.entry(k, v));
            else if (!before.equals(v)) updates.add(Map.entry(k, v));
        });
        if (!updates.isEmpty()) {
            s.batch("UPDATE " + t.worldRoles + " SET override_bits=?,template_id=? WHERE island_id=? AND world_key=? AND role_id=?",
                    updates, (p, e) -> p.setBytes(1, e.getValue().bits().encode()).setString(2, e.getValue().template())
                            .setString(3, id).setString(4, e.getKey().world).setString(5, e.getKey().role));
        }
        if (!inserts.isEmpty()) {
            s.batch("INSERT INTO " + t.worldRoles + "(island_id,world_key,role_id,override_bits,template_id) VALUES(?,?,?,?,?)",
                    inserts, (p, e) -> p.setString(1, id).setString(2, e.getKey().world).setString(3, e.getKey().role)
                            .setBytes(4, e.getValue().bits().encode()).setString(5, e.getValue().template()));
        }
    }

    private static void syncMembers(
            SqlSession s, SkySchema t, String id,
            Map<MemberKey, TriStateBitSet> old, Map<MemberKey, TriStateBitSet> next
    ) {
        List<MemberKey> deletes = new ArrayList<>();
        old.forEach((k, v) -> {
            if (!next.containsKey(k)) deletes.add(k);
        });
        if (!deletes.isEmpty()) {
            s.batch("DELETE FROM " + t.worldMembers + " WHERE island_id=? AND world_key=? AND player_uuid=?", deletes,
                    (p, k) -> p.setString(1, id).setString(2, k.world).setString(3, k.player.toString()));
        }
        List<Map.Entry<MemberKey, TriStateBitSet>> updates = new ArrayList<>();
        List<Map.Entry<MemberKey, TriStateBitSet>> inserts = new ArrayList<>();
        next.forEach((k, v) -> {
            TriStateBitSet before = old.get(k);
            if (before == null) inserts.add(Map.entry(k, v));
            else if (!before.equals(v)) updates.add(Map.entry(k, v));
        });
        if (!updates.isEmpty()) {
            s.batch("UPDATE " + t.worldMembers + " SET override_bits=? WHERE island_id=? AND world_key=? AND player_uuid=?",
                    updates, (p, e) -> p.setBytes(1, e.getValue().encode()).setString(2, id)
                            .setString(3, e.getKey().world).setString(4, e.getKey().player.toString()));
        }
        if (!inserts.isEmpty()) {
            s.batch("INSERT INTO " + t.worldMembers + "(island_id,world_key,player_uuid,override_bits) VALUES(?,?,?,?)",
                    inserts, (p, e) -> p.setString(1, id).setString(2, e.getKey().world)
                            .setString(3, e.getKey().player.toString()).setBytes(4, e.getValue().encode()));
        }
    }

    private static Map<RoleKey, IslandData.WorldRole> flattenRoles(Map<String, IslandData.WorldAccess> worlds) {
        Map<RoleKey, IslandData.WorldRole> flat = new HashMap<>();
        worlds.forEach((world, wa) -> wa.roles.forEach((role, wr) -> flat.put(new RoleKey(world, role), wr)));
        return flat;
    }

    private static Map<MemberKey, TriStateBitSet> flattenMembers(Map<String, IslandData.WorldAccess> worlds) {
        Map<MemberKey, TriStateBitSet> flat = new HashMap<>();
        worlds.forEach((world, wa) -> wa.members.forEach((uid, bits) -> {
            if (!bits.equals(TriStateBitSet.EMPTY)) flat.put(new MemberKey(world, uid), bits);
        }));
        return flat;
    }

    private static void putAccess(IslandData d, SqlRow r, int c) {
        String world = r.getString(c);
        IslandData.WorldAccess wa = d.worlds.computeIfAbsent(world, ignored -> new IslandData.WorldAccess());
        wa.locked = r.getInt(c + 1) != 0;
        wa.preset = r.getString(c + 2);
        wa.visitors = decode(r.getBytes(c + 3));
        wa.rules = decode(r.getBytes(c + 4));
    }

    private static void putRole(IslandData d, SqlRow r, int c) {
        String world = r.getString(c);
        IslandData.WorldAccess wa = d.worlds.computeIfAbsent(world, ignored -> new IslandData.WorldAccess());
        wa.roles.put(r.getString(c + 1), new IslandData.WorldRole(decode(r.getBytes(c + 2)), r.nullableString(c + 3)));
    }

    private static void putMember(IslandData d, SqlRow r, int c) {
        String world = r.getString(c);
        IslandData.WorldAccess wa = d.worlds.computeIfAbsent(world, ignored -> new IslandData.WorldAccess());
        wa.members.put(UUID.fromString(r.getString(c + 1)), decode(r.getBytes(c + 2)));
    }

    private static TriStateBitSet decode(byte @Nullable [] bytes) {
        return TriStateBitSet.decode(Objects.requireNonNull(bytes, "Missing world permission bits"));
    }
}
