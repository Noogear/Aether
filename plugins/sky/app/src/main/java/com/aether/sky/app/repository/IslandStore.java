package com.aether.sky.app.repository;

import com.aether.sky.api.AuditLogService.AuditAction;
import com.aether.core.db.SqlParams;
import com.aether.core.db.SqlRow;
import com.aether.core.db.SqlSession;
import com.aether.core.spatial.PackedPos;
import com.aether.sky.api.GameModeProfile;
import com.aether.sky.api.Island;
import com.aether.sky.api.SkyEvents.Changed.Kind;
import com.aether.sky.api.SkyProblem;
import com.aether.sky.app.island.IslandData;
import com.aether.sky.app.permission.IslandPermissions;
import com.aether.sky.app.storage.IslandSpotCodec;
import com.aether.sky.app.storage.IslandTemplateCodec;
import com.aether.sky.app.storage.SkyAudit;
import com.aether.sky.app.storage.SkySchema;
import com.aether.sky.domain.IslandStatus;
import com.aether.sky.domain.SpiralGrid;
import com.aether.sky.domain.TriStateBitSet;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** Reads and writes island data in the current SQL transaction. */
public final class IslandStore {
    /** Stored island and archive state for administrative recovery. */
    public record ArchivedIsland(Island island, IslandStatus status) {}
    private static final String HEAD = "id,owner_uuid,name,grid_x,grid_z,size_chunks,blueprint,version,max_size_chunks,last_active_at";
    private final IslandTemplateCache definitions = new IslandTemplateCache(true);
    final SkySchema t;
    public final GameModeProfile profile;
    public final SpiralGrid grid;

    public IslandStore(SkySchema schema, GameModeProfile profile) {
        this.t = schema;
        this.profile = profile;
        var cfg = profile.grid();
        grid = new SpiralGrid(cfg.spacing(), cfg.maximum());
        grid.checkedSize(cfg.initial());
    }

    public void init(SqlSession s) {
        long now = System.currentTimeMillis();
        s.update("UPDATE " + t.islands + " SET last_active_at=? WHERE game_mode=? AND last_active_at=0",
                p -> p.setLong(1, now).setString(2, profile.id()));
        s.update("UPDATE " + t.islands + " SET deleted_at=? WHERE game_mode=? AND status='SOFT_DELETED' AND deleted_at=0",
                p -> p.setLong(1, now).setString(2, profile.id()));
        Integer spacing = s.queryOne("SELECT spacing FROM " + t.grid + " WHERE game_mode=?",
                p -> p.setString(1, profile.id()), row -> row.getInt(1));
        if (spacing == null) {
            s.update("INSERT INTO " + t.grid + "(game_mode,next_spiral_index,spacing) VALUES(?,1,?)",
                    p -> p.setString(1, profile.id()).setInt(2, grid.spacing()));
        } else if (spacing != grid.spacing()) {
            throw new SkyProblem("errors.spacing");
        }
        s.update("DELETE FROM " + t.coops + " WHERE expires_at<=? OR until_logout=1 OR revoke_owner_offline=1 OR revoke_team_offline=1",
                p -> p.setLong(1, System.currentTimeMillis()));
    }

    /** Scans a single transaction in ID order. Only the preload prefix includes homes and metadata. */
    public void scanActive(SqlSession s, int preload, BiConsumer<IslandData, Boolean> accept) {
        // Cold rows must release their decoded source once this scan has produced its snapshots.
        var cold = new IslandTemplateCache(false);
        String after = "";
        while (true) {
            boolean full = preload > 0;
            int limit = full ? Math.min(preload, SkySchema.ISLAND_BATCH) : SkySchema.ISLAND_BATCH;
            var page = activePage(s, after, limit, full, full ? definitions : cold);
            if (page.isEmpty()) return;
            String first = page.firstEntry().getKey();
            String last = page.lastEntry().getKey();
            String filter = " JOIN " + t.islands + " i ON i.id=c.island_id"
                    + " WHERE i.game_mode=? AND i.status='ACTIVE' AND i.id BETWEEN ? AND ?";
            children(s, filter, p -> p.setString(1, profile.id()).setString(2, first).setString(3, last),
                    r -> page.get(r.getString(1)), full);
            for (var data : page.values()) {
                data.validate();
                accept.accept(data, full);
            }
            if (page.size() < limit) return;
            after = last;
            if (full) preload -= limit;
        }
    }

    private LinkedHashMap<String, IslandData> activePage(SqlSession s, String after, int limit, boolean full,
                                                         IslandTemplateCache source) {
        var page = LinkedHashMap.<String, IslandData>newLinkedHashMap(limit);
        String sql = select(full) + " WHERE game_mode=? AND status='ACTIVE' AND id>? ORDER BY id LIMIT ?";
        s.forEachRow(sql, p -> p.setString(1, profile.id()).setString(2, after).setInt(3, limit),
                r -> page.put(r.getString(1), mapHeader(r, full, source)));
        return page;
    }

    private String select(boolean full) {
        return "SELECT " + HEAD + ",templates_blob" + (full ? ",status,spiral_index,created_at,homes_blob,description" : "")
                + " FROM " + t.islandsWithTemplates();
    }

    private Island header(SqlRow row) {
        int limit = row.getInt(9);
        var area = new Island.Area(row.getInt(4), row.getInt(5), grid.spacing(), row.getInt(6),
                limit == 0 ? grid.maximum() : Math.min(limit, grid.maximum()), profile.grid().baseY());
        return new Island(UUID.fromString(row.getString(1)), UUID.fromString(row.getString(2)), row.getString(3),
                area, row.getString(7), row.getLong(8));
    }

    private IslandData mapHeader(SqlRow row, boolean full, IslandTemplateCache source) {
        var data = new IslandData(header(row), full ? IslandStatus.valueOf(row.getString(12)) : IslandStatus.ACTIVE,
                full ? row.getLong(13) : 0, profile.id(), full ? row.getLong(14) : 0);
        data.lastActiveAt(row.getLong(10));
        if (full) data.describe(Objects.requireNonNullElse(row.getString(16), ""));
        var templates = row.getBytes(11);
        if (templates == null) throw new IllegalStateException("Missing templates for " + data.id());
        data.setTemplates(source.decode(templates));
        if (full) IslandSpotCodec.decodeHomes(Objects.requireNonNull(row.getBytes(15), "Missing island homes"), data.homes());
        return data;
    }

    private static TriStateBitSet decodeBits(byte @Nullable [] bytes) {
        return TriStateBitSet.decode(Objects.requireNonNull(bytes, "Missing permission bits"));
    }

    public @Nullable IslandData load(SqlSession s, UUID id) {
        String key = id.toString();
        var data = s.queryOne(select(true) + " WHERE id=? AND game_mode=?",
                p -> p.setString(1, key).setString(2, profile.id()), row -> mapHeader(row, true, definitions));
        if (data == null) return null;
        children(s, " WHERE c.island_id=?", p -> p.setString(1, key), ignored -> data, true);
        data.validate();
        return data;
    }

    private void children(SqlSession s, String filter, SqlSession.ParamBinder bind, Function<SqlRow, IslandData> island, boolean full) {
        s.forEachRow("SELECT c.island_id,c.player_uuid,c.template_id,c.override_bits,c.active_member_lock IS NOT NULL,c.joined_at FROM "
                + t.members + " c" + filter, bind, r -> {
            var data = island.apply(r);
            if (data.status().locksMembers() != r.getBoolean(5)) throw new IllegalStateException("Invalid membership lock");
            data.members().put(UUID.fromString(r.getString(2)), new IslandData.Member(r.getString(3), decodeBits(r.getBytes(4)), r.getLong(6)));
        });
        s.forEachRow("SELECT c.island_id,c.player_uuid,c.expires_at,c.until_logout,c.template_id,"
                + "c.granted_by,c.granted_at,c.revoke_owner_offline,c.revoke_team_offline FROM " + t.coops + " c" + filter, bind,
                r -> island.apply(r).coops().put(UUID.fromString(r.getString(2)),
                        new IslandData.Coop(r.getLong(3), r.getInt(4) != 0, r.getString(5),
                                r.nullableString(6) == null ? null : UUID.fromString(r.getString(6)),
                                r.getLong(7), r.getInt(8) != 0, r.getInt(9) != 0)));
        s.forEachRow("SELECT c.island_id,c.player_uuid FROM " + t.bans + " c" + filter, bind,
                r -> island.apply(r).bans().add(UUID.fromString(r.getString(2))));
        s.forEachRow("SELECT c.island_id,c.world_key,c.locked,c.preset_id,c.visitor_bits,c.rule_bits FROM " + t.worldAccess + " c" + filter, bind,
                r -> island.apply(r).worlds().put(r.getString(2), new IslandData.WorldAccess(r.getString(4),
                        r.getInt(3) != 0, decodeBits(r.getBytes(5)), decodeBits(r.getBytes(6)))));
        s.forEachRow("SELECT c.island_id,c.world_key,c.player_uuid,c.override_bits FROM " + t.worldMembers + " c" + filter, bind, r -> {
            var access = island.apply(r).world(r.getString(2));
            if (access == null) throw new IllegalStateException("Missing world access for " + r.getString(1));
            access.members().put(UUID.fromString(r.getString(3)), decodeBits(r.getBytes(4)));
        });
        if (full) s.forEachRow("SELECT c.island_id,c.meta_key,c.meta_value FROM " + t.meta + " c" + filter, bind,
                r -> island.apply(r).meta().put(r.getString(2), r.getString(3)));
    }

    void insert(SqlSession s, IslandData d) {
        d.validate();
        s.update("INSERT INTO " + t.islands + " (owner_uuid,name,size_chunks,blueprint,status,version,"
                + "homes_blob,id,game_mode,grid_x,grid_z,spiral_index,created_at,last_active_at,max_size_chunks,description) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                p -> fields(p, d).setLong(6, d.version()).setBytes(7, IslandSpotCodec.encodeHomes(d.homes()))
                        .setString(8, d.id().toString()).setString(9, d.mode()).setInt(10, d.area().gridX())
                        .setInt(11, d.area().gridZ()).setLong(12, d.slot()).setLong(13, d.created())
                        .setLong(14, d.lastActiveAt()).setInt(15, d.area().maxSizeChunks()).setString(16, d.description()));
        s.update("INSERT INTO " + t.templates + "(island_id,templates_blob) VALUES(?,?)",
                p -> p.setString(1, d.id().toString()).setBytes(2, IslandTemplateCodec.encode(d.templates())));
        sync(s, new IslandData(d.view(), d.status(), d.slot(), d.mode(), d.created()), d);
    }

    void commit(SqlSession session, IslandData old, IslandData next, @Nullable UUID actor,
                @Nullable Kind kind, SqlSession.SqlVoidWork changes) {
        update(session, old, next);
        changes.execute(session);
        if (kind != null) SkyAudit.change(session, t, old, next, actor, kind);
    }

    public void update(SqlSession s, IslandData previous, IslandData d) {
        d.validate();
        if (d.version() != previous.version() || !previous.id().equals(d.id())) throw new IllegalStateException("Stale island");
        String id = d.id().toString();
        updateHeader(s, previous, d, id);
        updateTemplates(s, previous, d, id);
        sync(s, previous, d);
        d.advanceVersion();
    }

    private void updateHeader(SqlSession s, IslandData previous, IslandData d, String id) {
        boolean header = !d.description().equals(previous.description()) || d.status() != previous.status() || !d.view().equals(previous.view());
        boolean activate = d.status() == IslandStatus.ACTIVE && previous.status() != IslandStatus.ACTIVE;
        if (activate) d.lastActiveAt(Math.max(System.currentTimeMillis(), d.lastActiveAt()));
        boolean homes = !d.homes().equals(previous.homes());
        String sql = "UPDATE " + t.islands + " SET "
                + (header ? "owner_uuid=?,name=?,size_chunks=?,blueprint=?,status=?,max_size_chunks=?,description=?,deleted_at=?," : "")
                + (activate ? "last_active_at=?," : "") + (homes ? "homes_blob=?," : "") + "version=version+1 WHERE id=? AND version=?";
        int written = s.update(sql, p -> bindHeader(p, d, id, header, activate, homes));
        if (written != 1) throw new SkyProblem("errors.stale");
    }

    private static void bindHeader(SqlParams p, IslandData d, String id, boolean header, boolean activate, boolean homes) {
        if (header) fields(p, d).setInt(6, d.area().maxSizeChunks()).setString(7, d.description())
                .setLong(8, d.status() == IslandStatus.SOFT_DELETED ? System.currentTimeMillis() : 0);
        int i = header ? 9 : 1;
        if (activate) p.setLong(i++, d.lastActiveAt());
        if (homes) p.setBytes(i++, IslandSpotCodec.encodeHomes(d.homes()));
        p.setString(i, id).setLong(i + 1, d.version());
    }

    private void updateTemplates(SqlSession s, IslandData previous, IslandData d, String id) {
        if (!previous.templates().equals(d.templates())) {
            int changed = s.update("UPDATE " + t.templates + " SET templates_blob=? WHERE island_id=?",
                    p -> p.setBytes(1, IslandTemplateCodec.encode(d.templates())).setString(2, id));
            if (changed != 1) throw new IllegalStateException("Missing templates for " + id);
        }
    }

    private static SqlParams fields(SqlParams p, IslandData d) {
        return p.setString(1, d.owner().toString()).setString(2, d.name()).setInt(3, d.area().sizeChunks())
                .setString(4, d.blueprint()).setString(5, d.status().name());
    }

    private void sync(SqlSession s, IslandData old, IslandData d) {
        String id = d.id().toString();
        if (old.status().locksMembers() != d.status().locksMembers()) {
            String lock = d.status().locksMembers() ? "player_uuid" : "NULL";
            s.update("UPDATE " + t.members + " SET active_member_lock=" + lock + " WHERE island_id=?", p -> p.setString(1, id));
        }
        diffBatch(s, id, t.members, "player_uuid", old.members(), d.members(),
                "INSERT INTO " + t.members + "(active_member_lock,template_id,override_bits,joined_at,island_id,player_uuid) VALUES(?,?,?,?,?,?)",
                "UPDATE " + t.members + " SET active_member_lock=?,template_id=?,override_bits=?,joined_at=? WHERE island_id=? AND player_uuid=?",
                (p, e) -> p.setString(1, d.status().locksMembers() ? e.getKey().toString() : null)
                        .setString(2, e.getValue().template()).setBytes(3, e.getValue().bits().encode())
                        .setLong(4, e.getValue().joinedAt()).setString(5, id).setString(6, e.getKey().toString()));
        diffBatch(s, id, t.coops, "player_uuid", old.coops(), d.coops(),
                "INSERT INTO " + t.coops + "(expires_at,until_logout,template_id,granted_by,granted_at,"
                        + "revoke_owner_offline,revoke_team_offline,island_id,player_uuid) VALUES(?,?,?,?,?,?,?,?,?)",
                "UPDATE " + t.coops + " SET expires_at=?,until_logout=?,template_id=?,granted_by=?,granted_at=?,"
                        + "revoke_owner_offline=?,revoke_team_offline=? WHERE island_id=? AND player_uuid=?",
                (p, e) -> p.setLong(1, e.getValue().expires()).setInt(2, e.getValue().logout() ? 1 : 0)
                        .setString(3, e.getValue().template()).setString(4, java.util.Objects.toString(e.getValue().grantedBy(), null))
                        .setLong(5, e.getValue().grantedAt()).setInt(6, e.getValue().revokeOwnerOffline() ? 1 : 0)
                        .setInt(7, e.getValue().revokeTeamOffline() ? 1 : 0).setString(8, id).setString(9, e.getKey().toString()));
        diffBatch(s, id, t.meta, "meta_key", old.meta(), d.meta(),
                "INSERT INTO " + t.meta + "(meta_value,island_id,meta_key) VALUES(?,?,?)",
                "UPDATE " + t.meta + " SET meta_value=? WHERE island_id=? AND meta_key=?",
                (p, e) -> p.setString(1, e.getValue()).setString(2, id).setString(3, e.getKey()));
        syncBans(s, id, old.bans(), d.bans());
        IslandWorldStore.sync(s, t, old, d);
    }

    private void syncBans(SqlSession s, String id, java.util.Set<UUID> oldBans, java.util.Set<UUID> nextBans) {
        if (oldBans.equals(nextBans)) return;
        List<UUID> removed = new ArrayList<>();
        for (UUID uuid : oldBans) if (!nextBans.contains(uuid)) removed.add(uuid);
        if (!removed.isEmpty()) {
            s.batch("DELETE FROM " + t.bans + " WHERE island_id=? AND player_uuid=?", removed,
                    (p, uuid) -> p.setString(1, id).setString(2, uuid.toString()));
        }
        List<UUID> added = new ArrayList<>();
        for (UUID uuid : nextBans) if (!oldBans.contains(uuid)) added.add(uuid);
        if (!added.isEmpty()) {
            s.batch("INSERT INTO " + t.bans + "(island_id,player_uuid,banned_at) VALUES(?,?,?)", added,
                    (p, uuid) -> p.setString(1, id).setString(2, uuid.toString()).setLong(3, System.currentTimeMillis()));
        }
    }

    private static <K, V> void diffBatch(
            SqlSession s, String id, String table, String column, Map<K, V> old, Map<K, V> next,
            String insertSql, String updateSql, SqlSession.BatchBinder<Map.Entry<K, V>> binder
    ) {
        if (old.equals(next)) return;
        List<K> deletes = new ArrayList<>();
        old.forEach((key, value) -> {
            if (!next.containsKey(key)) deletes.add(key);
        });
        if (!deletes.isEmpty()) {
            s.batch("DELETE FROM " + table + " WHERE island_id=? AND " + column + "=?", deletes,
                    (p, key) -> p.setString(1, id).setString(2, key.toString()));
        }
        List<Map.Entry<K, V>> inserts = new ArrayList<>();
        List<Map.Entry<K, V>> updates = new ArrayList<>();
        for (var entry : next.entrySet()) {
            V prior = old.get(entry.getKey());
            if (prior == null) inserts.add(entry);
            else if (!Objects.equals(prior, entry.getValue())) updates.add(entry);
        }
        if (!updates.isEmpty()) s.batch(updateSql, updates, binder);
        if (!inserts.isEmpty()) s.batch(insertSql, inserts, binder);
    }

    public void audit(SqlSession s, UUID island, @Nullable UUID actor, AuditAction action, String detail) {
        SkyAudit.write(s, t, island, actor, action, detail);
    }

    /** Uncommitted candidate, revalidated by compare and swap after the world check. */
    public record Slot(long index, long cursor, boolean recycled, Island.Area area) {}

    public Slot candidate(SqlSession s, long from) {
        String mode = profile.id();
        Long next = s.queryOne("SELECT next_spiral_index FROM " + t.grid + " WHERE game_mode=?",
                p -> p.setString(1, mode), r -> r.getLong(1));
        if (next == null) throw new IllegalStateException("Missing grid");
        Long free = s.queryOne("SELECT spiral_index FROM " + t.recycled
                + " WHERE game_mode=? AND cleaned=1 AND drain_lease_until=0 AND spiral_index>=?"
                + " ORDER BY spiral_index LIMIT 1", p -> p.setString(1, mode).setLong(2, from), r -> r.getLong(1));
        long index = free == null ? Math.max(next, from) : free;
        long cell = grid.slot(index);
        var cfg = profile.grid();
        var area = new Island.Area(PackedPos.chunkX(cell), PackedPos.chunkZ(cell), cfg.spacing(), cfg.initial(), cfg.maximum(), cfg.baseY());
        return new Slot(index, next, free != null, area);
    }

    public @Nullable UUID reserve(SqlSession s, Slot slot, UUID owner, String name, String blueprint,
                                  IslandPermissions permissions, List<String> worldKeys) {
        if (worldKeys.isEmpty()) throw new IllegalArgumentException("Managed world keys must not be empty");
        String mode = profile.id();
        long index = slot.index();
        int changed = slot.recycled()
                ? s.update("DELETE FROM " + t.recycled + " WHERE game_mode=? AND spiral_index=? AND cleaned=1 AND drain_lease_until=0",
                        p -> p.setString(1, mode).setLong(2, index))
                : s.update("UPDATE " + t.grid + " SET next_spiral_index=? WHERE game_mode=? AND next_spiral_index=?",
                        p -> p.setLong(1, index + 1).setString(2, mode).setLong(3, slot.cursor()));
        if (changed == 0) return null;
        var area = slot.area();
        var view = new Island(UUID.randomUUID(), owner, name, area, blueprint, 0);
        var d = new IslandData(view, IslandStatus.CREATING, index, mode, System.currentTimeMillis());
        permissions.initialize(d, worldKeys);
        insert(s, d);
        return d.id();
    }

    public void recycle(SqlSession s, IslandData d, @Nullable UUID actor, boolean recordAudit) {
        d.status().transition(IslandStatus.DELETED);
        int changed = s.update("INSERT INTO " + t.recycled + "(game_mode,spiral_index,cleaned,drain_lease_until) "
                + "SELECT game_mode,spiral_index,0,0 FROM " + t.islands + " WHERE id=? AND version=? AND status='DELETING'",
                p -> p.setString(1, d.id().toString()).setLong(2, d.version()));
        if (changed != 1) throw new IllegalStateException("Stale retirement");
        s.update("DELETE FROM " + t.islands + " WHERE id=?", p -> p.setString(1, d.id().toString()));
        if (recordAudit) audit(s, d.id(), actor, AuditAction.PURGE, d.name());
    }

    public boolean hasLockedMembership(SqlSession s, UUID player) {
        return s.queryOne("SELECT 1 FROM " + t.members + " WHERE active_member_lock=?",
                p -> p.setString(1, player.toString()), r -> r.getInt(1)) != null;
    }

    public List<UUID> unfinished(SqlSession s) {
        return s.queryList("SELECT id FROM " + t.islands + " WHERE game_mode=? AND status IN ('CREATING','MUTATING','DELETING')",
                p -> p.setString(1, profile.id()), r -> UUID.fromString(r.getString(1)));
    }

    public List<UUID> pendingRetirements(SqlSession s) {
        return s.queryList("SELECT id FROM " + t.islands + " WHERE game_mode=? AND status IN ('SETTLING','DELETING')",
                p -> p.setString(1, profile.id()), r -> UUID.fromString(r.getString(1)));
    }

    public Island purgeTarget(SqlSession s, UUID id) {
        var target = s.queryOne("SELECT " + HEAD + " FROM " + t.islands
                        + " WHERE game_mode=? AND id=? AND status IN ('SOFT_DELETED','QUARANTINED','DELETING')",
                p -> p.setString(1, profile.id()).setString(2, id.toString()), this::header);
        if (target == null) throw new SkyProblem("errors.purge");
        return target;
    }

    public List<Island> softDeleted(SqlSession s) {
        return s.queryList("SELECT " + HEAD + " FROM " + t.islands + " WHERE game_mode=? AND status='SOFT_DELETED' ORDER BY created_at DESC LIMIT 100",
                p -> p.setString(1, profile.id()), this::header);
    }

    public List<ArchivedIsland> quarantined(SqlSession s) {
        return s.queryList("SELECT " + HEAD + ",status FROM " + t.islands
                        + " WHERE game_mode=? AND status IN ('QUARANTINED','SETTLING','DELETING') ORDER BY created_at DESC LIMIT 100",
                p -> p.setString(1, profile.id()),
                row -> new ArchivedIsland(header(row), IslandStatus.valueOf(row.getString(11))));
    }

    public List<UUID> conflictingMembers(SqlSession s, UUID islandId) {
        return s.queryList("SELECT m1.player_uuid FROM " + t.members + " m1 JOIN " + t.members
                + " m2 ON m1.player_uuid=m2.active_member_lock WHERE m1.island_id=? AND m2.island_id<>?",
                p -> p.setString(1, islandId.toString()).setString(2, islandId.toString()),
                r -> UUID.fromString(r.getString(1)));
    }
}
