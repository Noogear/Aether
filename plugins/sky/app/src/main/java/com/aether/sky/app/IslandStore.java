package com.aether.sky.app;

import com.aether.core.db.SqlParams;
import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.core.spatial.PackedPos;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.app.grid.IslandGridDirectory;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.SpiralGrid;
import com.aether.sky.domain.TriStateBitSet;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static com.aether.core.db.SqlSession.ParamBinder.NONE;

final class IslandStore {
    private static final String HEAD = "id,owner_uuid,name,grid_x,grid_z,size_chunks,blueprint,locked,version";
    final SkySchema t;
    final GameModeProfile profile;
    final SpiralGrid grid;

    IslandStore(SkySchema schema, GameModeProfile profile) {
        this.t = schema;
        this.profile = profile;
        var cfg = profile.grid();
        grid = new SpiralGrid(cfg.spacing(), cfg.maximum());
        grid.checkedSize(cfg.initial());
    }

    void init(SqlSession s) {
        Integer spacing = s.queryOne("SELECT spacing FROM " + t.grid + " WHERE game_mode=?",
                p -> p.setString(1, profile.id()), row -> row.getInt(1));
        if (spacing == null) {
            s.update("INSERT INTO " + t.grid + "(game_mode,next_spiral_index,spacing) VALUES(?,1,?)",
                    p -> p.setString(1, profile.id()).setInt(2, grid.spacing()));
        } else if (spacing != grid.spacing()) {
            throw new SkyProblem("errors.spacing");
        }
        s.update("DELETE FROM " + t.coops + " WHERE expires_at<=? OR until_logout=1",
                p -> p.setLong(1, System.currentTimeMillis()));
    }

    void index(SqlSession s, IslandGridDirectory directory) {
        SqlSession.ParamBinder byMode = p -> p.setString(1, profile.id());
        s.forEachRow("SELECT " + HEAD + " FROM " + t.islands + " WHERE game_mode=? AND status='ACTIVE'",
                byMode, row -> directory.put(header(row)));
        s.forEachRow("SELECT m.island_id,m.player_uuid FROM " + t.members + " m JOIN " + t.islands
                + " i ON i.id=m.island_id WHERE i.game_mode=? AND i.status='ACTIVE' AND m.active_member_lock IS NOT NULL",
                byMode, row -> directory.member(UUID.fromString(row.getString(2)), UUID.fromString(row.getString(1))));
        s.forEachRow("SELECT b.island_id,b.player_uuid FROM " + t.bans + " b JOIN " + t.islands
                + " i ON i.id=b.island_id WHERE i.game_mode=? AND i.status='ACTIVE'",
                byMode, row -> directory.indexBan(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2))));
    }

    /** Loads all active islands for this mode in 6 streamed bulk queries instead of 6N per-island queries. */
    Map<UUID, IslandData> loadAllActive(SqlSession s, int limit) {
        SqlSession.ParamBinder byMode = p -> p.setString(1, profile.id());
        Map<UUID, IslandData> map = new HashMap<>();
        String headSql = "SELECT " + HEAD + ",status,spiral_index,game_mode,created_at,preset_id,visitor_bits,rule_bits,homes_blob FROM "
                + t.islands + " WHERE game_mode=? AND status='ACTIVE'";
        s.forEachRow(headSql, byMode, row -> {
            if (map.size() >= limit) return;
            IslandData d = mapHeader(row);
            map.put(d.id, d);
        });
        if (map.isEmpty()) return map;
        loadAllChildren(s, byMode, map);
        return map;
    }

    private void loadAllChildren(SqlSession s, SqlSession.ParamBinder byMode, Map<UUID, IslandData> map) {
        String join = " JOIN " + t.islands + " i ON i.id=c.island_id WHERE i.game_mode=? AND i.status='ACTIVE'";
        s.forEachRow("SELECT c.island_id,c.role_id,c.priority,c.override_bits,c.template_id FROM " + t.roles + " c" + join, byMode, r -> {
            var d = map.get(UUID.fromString(r.getString(1)));
            if (d != null) putRole(d, r, 2);
        });
        s.forEachRow("SELECT c.island_id,c.player_uuid,c.role_id,c.override_bits FROM " + t.members + " c" + join, byMode, r -> {
            var d = map.get(UUID.fromString(r.getString(1)));
            if (d != null) putMember(d, r, 2);
        });
        s.forEachRow("SELECT c.island_id,c.player_uuid,c.expires_at,c.until_logout,c.role_id FROM " + t.coops + " c" + join, byMode, r -> {
            var d = map.get(UUID.fromString(r.getString(1)));
            if (d != null) putCoop(d, r, 2);
        });
        s.forEachRow("SELECT c.island_id,c.player_uuid FROM " + t.bans + " c" + join, byMode, r -> {
            var d = map.get(UUID.fromString(r.getString(1)));
            if (d != null) d.bans.add(UUID.fromString(r.getString(2)));
        });
        s.forEachRow("SELECT c.island_id,c.meta_key,c.meta_value FROM " + t.meta + " c" + join, byMode, r -> {
            var d = map.get(UUID.fromString(r.getString(1)));
            if (d != null) d.meta.put(r.getString(2), r.getString(3));
        });
        map.values().forEach(IslandData::validate);
    }

    private static void putRole(IslandData d, SqlRow r, int c) {
        d.roles.put(r.getString(c), new IslandData.Role(r.getInt(c + 1), decodeBits(r.getBytes(c + 2)), r.nullableString(c + 3)));
    }

    private static void putMember(IslandData d, SqlRow r, int c) {
        d.members.put(UUID.fromString(r.getString(c)), new IslandData.Member(r.getString(c + 1), decodeBits(r.getBytes(c + 2))));
    }

    private static void putCoop(IslandData d, SqlRow r, int c) {
        d.coops.put(UUID.fromString(r.getString(c)), new IslandData.Coop(r.getLong(c + 1), r.getInt(c + 2) != 0, r.getString(c + 3)));
    }

    private Island header(SqlRow row) {
        var area = new Island.Area(row.getInt(4), row.getInt(5), grid.spacing(), row.getInt(6), grid.maximum(), profile.grid().baseY());
        return new Island(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2)), row.getString(3),
                area, row.getString(7), row.getInt(8) != 0, row.getLong(9));
    }

    private IslandData mapHeader(SqlRow row) {
        var state = new IslandData(header(row), IslandStatus.valueOf(row.getString(10)), row.getLong(11), row.getString(12), row.getLong(13));
        state.preset = row.getString(14);
        state.visitors = decodeBits(row.getBytes(15));
        state.rules = decodeBits(row.getBytes(16));
        IslandBinary.homes(row.getBytes(17), state.homes);
        return state;
    }

    private static TriStateBitSet decodeBits(byte @Nullable [] bytes) {
        return TriStateBitSet.decode(Objects.requireNonNull(bytes, "Missing permission bits"));
    }

    @Nullable IslandData load(SqlSession s, UUID id) {
        String sql = "SELECT " + HEAD + ",status,spiral_index,game_mode,created_at,preset_id,visitor_bits,rule_bits,homes_blob FROM "
                + t.islands + " WHERE id=? AND game_mode=?";
        var data = s.queryOne(sql, p -> p.setString(1, id.toString()).setString(2, profile.id()), this::mapHeader);
        if (data != null) children(s, data);
        return data;
    }

    private void children(SqlSession s, IslandData d) {
        SqlSession.ParamBinder bind = p -> p.setString(1, d.id.toString());
        s.forEachRow("SELECT role_id,priority,override_bits,template_id FROM " + t.roles + " WHERE island_id=?", bind, r -> putRole(d, r, 1));
        s.forEachRow("SELECT player_uuid,role_id,override_bits FROM " + t.members + " WHERE island_id=?", bind, r -> putMember(d, r, 1));
        s.forEachRow("SELECT player_uuid,expires_at,until_logout,role_id FROM " + t.coops + " WHERE island_id=?", bind, r -> putCoop(d, r, 1));
        s.forEachRow("SELECT player_uuid FROM " + t.bans + " WHERE island_id=?", bind,
                r -> d.bans.add(UUID.fromString(r.getString(1))));
        s.forEachRow("SELECT meta_key,meta_value FROM " + t.meta + " WHERE island_id=?", bind,
                r -> d.meta.put(r.getString(1), r.getString(2)));
        d.validate();
    }

    void insert(SqlSession s, IslandData d) {
        d.validate();
        s.update("INSERT INTO " + t.islands + " (owner_uuid,name,size_chunks,blueprint,locked,status,version,preset_id,visitor_bits,"
                + "rule_bits,homes_blob,id,game_mode,grid_x,grid_z,spiral_index,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                p -> fields(p, d, d.version).setString(13, d.mode).setInt(14, d.area.gridX())
                        .setInt(15, d.area.gridZ()).setLong(16, d.slot).setLong(17, d.created));
        sync(s, new IslandData(d.view(), d.status, d.slot, d.mode, d.created), d);
    }

    CompletableFuture<IslandData> commit(IslandData previous, IslandData next, @Nullable UUID actor, @Nullable Kind kind,
                                         SqlSession.SqlVoidWork changes) {
        return t.db.writeAsync(s -> {
            update(s, previous, next);
            changes.execute(s);
            if (kind != null) audit(s, next.id, actor, kind.name(), next.name);
            return next;
        });
    }

    void update(SqlSession s, IslandData previous, IslandData d) {
        d.validate();
        if (d.version != previous.version || !previous.id.equals(d.id)) throw new IllegalStateException("Stale island");
        long nextVersion = previous.version + 1;
        int written = s.update("UPDATE " + t.islands + " SET owner_uuid=?,name=?,size_chunks=?,blueprint=?,locked=?,status=?,"
                + "version=?,preset_id=?,visitor_bits=?,rule_bits=?,homes_blob=? WHERE id=? AND version=?",
                p -> fields(p, d, nextVersion).setLong(13, previous.version));
        if (written != 1) throw new SkyProblem("errors.stale");
        d.version = nextVersion;
        sync(s, previous, d);
    }

    private static SqlParams fields(SqlParams p, IslandData d, long version) {
        return p.setString(1, d.owner.toString()).setString(2, d.name).setInt(3, d.area.sizeChunks()).setString(4, d.blueprint)
                .setInt(5, d.locked ? 1 : 0).setString(6, d.status.name()).setLong(7, version).setString(8, d.preset)
                .setBytes(9, d.visitors.encode()).setBytes(10, d.rules.encode()).setBytes(11, IslandBinary.homes(d.homes)).setString(12, d.id.toString());
    }

    private void sync(SqlSession s, IslandData old, IslandData d) {
        String id = d.id.toString();
        diffBatch(s, id, t.roles, "role_id", old.roles, d.roles,
                "INSERT INTO " + t.roles + "(island_id,role_id,priority,override_bits,template_id,binding_mode) VALUES(?,?,?,?,?,?)",
                (p, e) -> p.setString(1, id).setString(2, e.getKey()).setInt(3, e.getValue().priority())
                        .setBytes(4, e.getValue().bits().encode()).setString(5, e.getValue().template())
                        .setString(6, e.getValue().template() == null ? "SNAPSHOT" : "LINKED"));
        if (old.status.locksMembers() != d.status.locksMembers()) {
            String lock = d.status.locksMembers() ? "player_uuid" : "NULL";
            s.update("UPDATE " + t.members + " SET active_member_lock=" + lock + " WHERE island_id=?", p -> p.setString(1, id));
        }
        diffBatch(s, id, t.members, "player_uuid", old.members, d.members,
                "INSERT INTO " + t.members + "(island_id,player_uuid,active_member_lock,role_id,override_bits) VALUES(?,?,?,?,?)",
                (p, e) -> p.setString(1, id).setString(2, e.getKey().toString())
                        .setString(3, d.status.locksMembers() ? e.getKey().toString() : null)
                        .setString(4, e.getValue().role()).setBytes(5, e.getValue().bits().encode()));
        diffBatch(s, id, t.coops, "player_uuid", old.coops, d.coops,
                "INSERT INTO " + t.coops + "(island_id,player_uuid,expires_at,until_logout,role_id) VALUES(?,?,?,?,?)",
                (p, e) -> p.setString(1, id).setString(2, e.getKey().toString()).setLong(3, e.getValue().expires())
                        .setInt(4, e.getValue().logout() ? 1 : 0).setString(5, e.getValue().role()));
        diffBatch(s, id, t.meta, "meta_key", old.meta, d.meta,
                "INSERT INTO " + t.meta + "(island_id,meta_key,meta_value) VALUES(?,?,?)",
                (p, e) -> p.setString(1, id).setString(2, e.getKey()).setString(3, e.getValue()));
        syncBans(s, id, old.bans, d.bans);
    }

    private void syncBans(SqlSession s, String id, java.util.Set<UUID> oldBans, java.util.Set<UUID> nextBans) {
        List<UUID> removed = new ArrayList<>();
        for (UUID uuid : oldBans) if (!nextBans.contains(uuid)) removed.add(uuid);
        if (!removed.isEmpty()) {
            s.batch("DELETE FROM " + t.bans + " WHERE island_id=? AND player_uuid=?", removed,
                    (p, uuid) -> p.setString(1, id).setString(2, uuid.toString()));
        }
        List<UUID> added = new ArrayList<>();
        for (UUID uuid : nextBans) if (!oldBans.contains(uuid)) added.add(uuid);
        if (!added.isEmpty()) {
            s.batch("INSERT INTO " + t.bans + "(island_id,player_uuid) VALUES(?,?)", added,
                    (p, uuid) -> p.setString(1, id).setString(2, uuid.toString()));
        }
    }

    private static <K, V> void diffBatch(
            SqlSession s, String id, String table, String column, Map<K, V> old, Map<K, V> next,
            String insertSql, SqlSession.BatchBinder<Map.Entry<K, V>> binder
    ) {
        List<K> deletes = new ArrayList<>();
        old.forEach((key, value) -> {
            if (!Objects.equals(next.get(key), value)) deletes.add(key);
        });
        if (!deletes.isEmpty()) {
            s.batch("DELETE FROM " + table + " WHERE island_id=? AND " + column + "=?", deletes,
                    (p, key) -> p.setString(1, id).setString(2, key.toString()));
        }
        List<Map.Entry<K, V>> inserts = new ArrayList<>();
        next.forEach((key, value) -> {
            if (!Objects.equals(old.get(key), value)) inserts.add(Map.entry(key, value));
        });
        if (!inserts.isEmpty()) s.batch(insertSql, inserts, binder);
    }

    void audit(SqlSession s, UUID island, @Nullable UUID actor, String action, String detail) {
        s.update("INSERT INTO " + t.audit + "(id,island_id,actor_uuid,action,detail,created_at) VALUES(?,?,?,?,?,?)",
                p -> p.setString(1, UUID.randomUUID().toString()).setString(2, island.toString())
                        .setString(3, actor == null ? null : actor.toString()).setString(4, action).setString(5, detail).setLong(6, System.currentTimeMillis()));
    }

    UUID reserve(SqlSession s, UUID owner, String name, String blueprint, IslandPermissions permissions) {
        String mode = profile.id();
        Long next = s.queryOne("SELECT next_spiral_index FROM " + t.grid + " WHERE game_mode=?" + t.rowLock(),
                p -> p.setString(1, mode), r -> r.getLong(1));
        if (next == null) throw new IllegalStateException("Missing grid");
        Long free = s.queryOne("SELECT spiral_index FROM " + t.recycled + " WHERE game_mode=? AND drain_lease_until=0 AND "
                + "dirty_chunks_blob IS NULL AND dirty_biomes IS NULL ORDER BY spiral_index LIMIT 1", p -> p.setString(1, mode), r -> r.getLong(1));
        if (free == null) {
            s.update("UPDATE " + t.grid + " SET next_spiral_index=? WHERE game_mode=?", p -> p.setLong(1, next + 1).setString(2, mode));
        } else {
            s.update("DELETE FROM " + t.recycled + " WHERE game_mode=? AND spiral_index=?",
                    p -> p.setString(1, mode).setLong(2, free));
        }
        long index = free == null ? next : free;
        long cell = grid.slot(index);
        var cfg = profile.grid();
        var area = new Island.Area(PackedPos.chunkX(cell), PackedPos.chunkZ(cell), cfg.spacing(), cfg.initial(), cfg.maximum(), cfg.baseY());
        var view = new Island(UUID.randomUUID(), owner, name, area, blueprint, true, 0);
        var d = new IslandData(view, IslandStatus.CREATING, index, mode, System.currentTimeMillis());
        permissions.initialize(d);
        insert(s, d);
        return d.id;
    }

    void recycle(SqlSession s, IslandData d) {
        d.status.transition(IslandStatus.DELETED);
        int changed = s.update("INSERT INTO " + t.recycled + "(game_mode,spiral_index,dirty_chunks_blob,dirty_biomes,drain_lease_until) "
                + "SELECT game_mode,spiral_index,dirty_chunks_blob,dirty_biomes,0 FROM " + t.islands + " WHERE id=? AND version=? AND status='DELETING'",
                p -> p.setString(1, d.id.toString()).setLong(2, d.version));
        if (changed != 1) throw new IllegalStateException("Stale retirement");
        s.update("DELETE FROM " + t.islands + " WHERE id=?", p -> p.setString(1, d.id.toString()));
        s.update("DELETE FROM " + t.templates + " WHERE source=?", p -> p.setString(1, d.id.toString()));
    }

    List<UUID> unfinished(SqlSession s) {
        return s.queryList("SELECT id FROM " + t.islands + " WHERE game_mode=? AND status IN ('CREATING','MUTATING','DELETING')",
                p -> p.setString(1, profile.id()), r -> UUID.fromString(r.getString(1)));
    }

    List<Island> softDeleted(SqlSession s) {
        return s.queryList("SELECT " + HEAD + " FROM " + t.islands + " WHERE game_mode=? AND status='SOFT_DELETED' ORDER BY created_at DESC LIMIT 100",
                p -> p.setString(1, profile.id()), this::header);
    }

    List<UUID> conflictingMembers(SqlSession s, UUID islandId) {
        return s.queryList("SELECT m1.player_uuid FROM " + t.members + " m1 JOIN " + t.members
                + " m2 ON m1.player_uuid=m2.active_member_lock WHERE m1.island_id=? AND m2.island_id<>?",
                p -> p.setString(1, islandId.toString()).setString(2, islandId.toString()),
                r -> UUID.fromString(r.getString(1)));
    }
}
