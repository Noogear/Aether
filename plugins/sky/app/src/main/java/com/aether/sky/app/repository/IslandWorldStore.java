package com.aether.sky.app.repository;

import com.aether.core.db.SqlSession;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.TriStateBitSet;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Persists changes to world access and individual world overrides. */
final class IslandWorldStore {
    private record MemberKey(String world, UUID player) {}

    private IslandWorldStore() {}

    static void sync(SqlSession s, SkySchema t, IslandData old, IslandData next) {
        if (old.sameWorlds(next)) return;
        String id = next.id().toString();
        syncAccess(s, t, id, old.worlds(), next.worlds());
        syncMembers(s, t, id, flattenMembers(old.worlds()), flattenMembers(next.worlds()));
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
                    updates, (p, e) -> p.setInt(1, e.getValue().locked() ? 1 : 0).setString(2, e.getValue().preset())
                            .setBytes(3, e.getValue().visitors().encode()).setBytes(4, e.getValue().rules().encode())
                            .setString(5, id).setString(6, e.getKey()));
        }
        if (!inserts.isEmpty()) {
            s.batch("INSERT INTO " + t.worldAccess + "(island_id,world_key,locked,preset_id,visitor_bits,rule_bits) VALUES(?,?,?,?,?,?)",
                    inserts, (p, e) -> p.setString(1, id).setString(2, e.getKey())
                            .setInt(3, e.getValue().locked() ? 1 : 0).setString(4, e.getValue().preset())
                            .setBytes(5, e.getValue().visitors().encode()).setBytes(6, e.getValue().rules().encode()));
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

    private static Map<MemberKey, TriStateBitSet> flattenMembers(Map<String, IslandData.WorldAccess> worlds) {
        Map<MemberKey, TriStateBitSet> flat = new HashMap<>();
        worlds.forEach((world, wa) -> wa.members().forEach((uid, bits) -> {
            if (!bits.equals(TriStateBitSet.EMPTY)) flat.put(new MemberKey(world, uid), bits);
        }));
        return flat;
    }
}
