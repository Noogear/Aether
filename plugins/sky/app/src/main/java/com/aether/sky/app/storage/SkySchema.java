package com.aether.sky.app.storage;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlDialect;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Resolves island table names, declarative extension dependencies, and initial schema. */
public final class SkySchema {
    public static final int ISLAND_BATCH = 512;
    public static final String PLAYER_COLUMNS = "player_uuid,last_name,last_name_lower,is_mode,border_color,flight,"
            + "create_until,reset_until,resets,uses_blob,pending,clear_pending,evict_pending";
    public final String permissions, grid, recycled, islands, templates, members, coops, bans, meta,
            worldAccess, worldMembers, players, stats, audit, system, pendingRefunds;
    public final DatabasePool db;
    private final Map<String, List<String>> extensionDeps = new LinkedHashMap<>();

    public SkySchema(DatabasePool db) {
        this.db = db;
        permissions = table("sky_permission_registry");
        grid = table("sky_grid_state");
        recycled = table("sky_recycled_slots");
        islands = table("sky_islands");
        templates = table("sky_island_templates");
        members = table("sky_island_members");
        coops = table("sky_island_coops");
        bans = table("sky_island_bans");
        meta = table("sky_island_meta");
        worldAccess = table("sky_island_world_access");
        worldMembers = table("sky_island_world_members");
        players = table("sky_players");
        stats = table("sky_player_stats");
        audit = table("sky_audit_log");
        system = table("sky_system_meta");
        pendingRefunds = table("sky_pending_refunds");
    }

    public synchronized String extension(String logicalName, List<String> dependsOn) {
        String physical = table(logicalName);
        if (!all().contains(physical)) {
            List<String> resolved = new ArrayList<>(dependsOn.size());
            for (String dep : dependsOn) resolved.add(table(dep));
            extensionDeps.put(physical, List.copyOf(resolved));
        }
        return physical;
    }

    public synchronized List<String> archiveTables() {
        List<String> result = new ArrayList<>(all());
        // The external ledger keeps advancing across island restores. Its live obligations must follow it.
        result.remove(pendingRefunds);
        Set<String> core = new LinkedHashSet<>(result);
        Object2IntOpenHashMap<String> inDegree = new Object2IntOpenHashMap<>();
        Map<String, List<String>> dependents = new LinkedHashMap<>();
        for (String ext : extensionDeps.keySet()) inDegree.put(ext, 0);
        for (var entry : extensionDeps.entrySet()) {
            for (String dep : entry.getValue()) {
                if (!core.contains(dep) && inDegree.containsKey(dep)) {
                    inDegree.addTo(entry.getKey(), 1);
                    dependents.computeIfAbsent(dep, ignored -> new ArrayList<>()).add(entry.getKey());
                }
            }
        }
        ArrayDeque<String> queue = new ArrayDeque<>();
        inDegree.object2IntEntrySet().stream()
                .filter(e -> e.getIntValue() == 0)
                .map(Map.Entry::getKey)
                .sorted()
                .forEach(queue::add);
        while (!queue.isEmpty()) {
            String next = queue.removeFirst();
            result.add(next);
            for (String child : dependents.getOrDefault(next, List.of())) {
                int left = inDegree.addTo(child, -1) - 1;
                if (left == 0) queue.addLast(child);
            }
        }
        if (result.size() != core.size() + extensionDeps.size()) {
            throw new IllegalStateException("Cyclic extension table dependency detected");
        }
        return List.copyOf(result);
    }

    public String table(String name) {
        if (!name.matches("sky_[a-z_]{1,48}")) throw new IllegalArgumentException(name);
        return db.tables().getOrDefault(name, name);
    }

    /** Keep orphaned headers visible so a missing template record aborts the read. */
    public String islandsWithTemplates() {
        return islands + " LEFT JOIN " + templates + " ON island_id=id";
    }

    public List<String> all() {
        return List.of(permissions, grid, recycled, islands, templates, members, coops, bans, meta,
                worldAccess, worldMembers, players, stats, audit, system, pendingRefunds);
    }

    public void migrate() {
        if (all().stream().distinct().count() != 16) throw new IllegalArgumentException("Duplicate Sky table names");
        String binary = switch (db.dialect()) {
            case POSTGRESQL -> "BYTEA";
            case MARIADB -> "LONGBLOB";
            case SQLITE -> "BLOB";
        };
        db.migrate("aether_sky_templates", List.of(
                new SchemaMigration(1, "Multi-world island permissions, lifecycle, stats and player state", schemaV1(binary)),
                new SchemaMigration(2, "Membership and collaboration policy", List.of(
                        "ALTER TABLE " + members + " ADD COLUMN joined_at BIGINT NOT NULL DEFAULT 0",
                        "ALTER TABLE " + bans + " ADD COLUMN banned_at BIGINT NOT NULL DEFAULT 0",
                        "ALTER TABLE " + coops + " ADD COLUMN granted_by VARCHAR(36)",
                        "ALTER TABLE " + coops + " ADD COLUMN granted_at BIGINT NOT NULL DEFAULT 0",
                        "ALTER TABLE " + coops + " ADD COLUMN revoke_owner_offline INT NOT NULL DEFAULT 0",
                        "ALTER TABLE " + coops + " ADD COLUMN revoke_team_offline INT NOT NULL DEFAULT 0"
                )),
                new SchemaMigration(3, "Audit subjects and player lookup", List.of(
                        "ALTER TABLE " + audit + " ADD COLUMN target_uuid VARCHAR(36)",
                        index(audit, "actor_uuid,created_at DESC"),
                        index(audit, "target_uuid,created_at DESC")
                )),
                new SchemaMigration(4, "Island activity, retention and profile", List.of(
                        "ALTER TABLE " + islands + " ADD COLUMN last_active_at BIGINT NOT NULL DEFAULT 0",
                        "ALTER TABLE " + islands + " ADD COLUMN deleted_at BIGINT NOT NULL DEFAULT 0",
                        "ALTER TABLE " + islands + " ADD COLUMN max_size_chunks INT NOT NULL DEFAULT 0",
                        "ALTER TABLE " + islands + " ADD COLUMN description TEXT",
                        "UPDATE " + islands + " SET description=(SELECT meta_value FROM " + meta
                                + " WHERE island_id=" + islands + ".id AND meta_key='description')",
                        "DELETE FROM " + meta + " WHERE meta_key='description'",
                        index(islands, "game_mode,status,last_active_at,id"),
                        index(islands, "game_mode,status,deleted_at,id")
                ))
        ));
    }

    private List<String> schemaV1(String binary) {
        return List.of(
                "CREATE TABLE " + permissions + " (kind VARCHAR(20), key_str VARCHAR(128) NOT NULL UNIQUE, parent_key VARCHAR(128) NOT NULL, id INT NOT NULL UNIQUE, PRIMARY KEY(kind,key_str))",
                "CREATE TABLE " + grid + " (game_mode VARCHAR(64) PRIMARY KEY, next_spiral_index BIGINT NOT NULL, spacing INT NOT NULL)",
                "CREATE TABLE " + recycled + " (game_mode VARCHAR(64), spiral_index BIGINT, cleaned INT NOT NULL"
                        + ", drain_lease_until BIGINT NOT NULL, PRIMARY KEY(game_mode,spiral_index))",
                islandTable(binary),
                child(templates, "templates_blob " + binary + " NOT NULL, PRIMARY KEY(island_id)"),
                child(members, "player_uuid VARCHAR(36), active_member_lock VARCHAR(36) UNIQUE, template_id VARCHAR(64) NOT NULL, override_bits " + binary
                        + " NOT NULL, PRIMARY KEY(island_id,player_uuid), CHECK(active_member_lock IS NULL OR active_member_lock=player_uuid)"),
                child(coops, "player_uuid VARCHAR(36), expires_at BIGINT NOT NULL, until_logout INT NOT NULL, template_id VARCHAR(64) NOT NULL, PRIMARY KEY(island_id,player_uuid)"),
                child(bans, "player_uuid VARCHAR(36), PRIMARY KEY(island_id,player_uuid)"),
                child(meta, "meta_key VARCHAR(128), meta_value TEXT NOT NULL, PRIMARY KEY(island_id,meta_key)"),
                child(worldAccess, "world_key VARCHAR(64) NOT NULL, locked INT NOT NULL, preset_id VARCHAR(32) NOT NULL,"
                        + " visitor_bits " + binary + " NOT NULL, rule_bits " + binary + " NOT NULL, PRIMARY KEY(island_id,world_key)"),
                child(worldMembers, "world_key VARCHAR(64) NOT NULL, player_uuid VARCHAR(36) NOT NULL, override_bits " + binary
                        + " NOT NULL, PRIMARY KEY(island_id,world_key,player_uuid)"),
                playerTable(),
                "CREATE TABLE " + stats + " (player_uuid VARCHAR(36) NOT NULL, stat_key VARCHAR(64) NOT NULL, stat_value INT NOT NULL, PRIMARY KEY(player_uuid,stat_key))",
                "CREATE TABLE " + audit + " (id VARCHAR(36) PRIMARY KEY, island_id VARCHAR(36), actor_uuid VARCHAR(36), action VARCHAR(64), detail TEXT, created_at BIGINT NOT NULL)",
                "CREATE TABLE " + system + " (meta_key VARCHAR(128) PRIMARY KEY, meta_value TEXT NOT NULL)",
                "CREATE TABLE " + pendingRefunds + " (tx_id VARCHAR(64) PRIMARY KEY, refund_id VARCHAR(36) NOT NULL,"
                        + " actor_uuid VARCHAR(36) NOT NULL, currency_code VARCHAR(64) NOT NULL,"
                        + " attempts INT NOT NULL, last_error TEXT, created_at BIGINT NOT NULL,"
                        + " stage VARCHAR(16) NOT NULL DEFAULT 'REFUND', reason VARCHAR(128))",
                index(islands, "owner_uuid"),
                index(islands, "game_mode,status,id"),
                index(coops, "player_uuid"),
                index(coops, "expires_at"),
                index(players, "last_name_lower"),
                index(audit, "created_at"),
                index(audit, "island_id,created_at DESC"),
                index(recycled, "game_mode,cleaned,drain_lease_until")
        );
    }

    private String islandTable(String binary) {
        return "CREATE TABLE " + islands + " (id VARCHAR(36) PRIMARY KEY, owner_uuid VARCHAR(36) NOT NULL, name VARCHAR(96) NOT NULL,"
                + " game_mode VARCHAR(64) NOT NULL, grid_x INT NOT NULL, grid_z INT NOT NULL, spiral_index BIGINT NOT NULL,"
                + " size_chunks INT NOT NULL CHECK(size_chunks>0), status VARCHAR(20) NOT NULL, version BIGINT NOT NULL,"
                + " blueprint VARCHAR(64) NOT NULL, homes_blob " + binary
                + ", created_at BIGINT NOT NULL,"
                + " UNIQUE(game_mode,grid_x,grid_z), UNIQUE(game_mode,spiral_index))";
    }

    private String playerTable() {
        return "CREATE TABLE " + players + " (player_uuid VARCHAR(36) PRIMARY KEY, last_name VARCHAR(64) NOT NULL, last_name_lower VARCHAR(64) NOT NULL,"
                + " is_mode VARCHAR(12) NOT NULL, border_color VARCHAR(12) NOT NULL, flight INT NOT NULL,"
                + " create_until BIGINT NOT NULL, reset_until BIGINT NOT NULL, resets INT NOT NULL, pending TEXT NOT NULL,"
                + " clear_pending INT NOT NULL, evict_pending VARCHAR(36) NOT NULL, uses_blob TEXT NOT NULL)";
    }

    private String child(String table, String fields) {
        return "CREATE TABLE " + table + " (island_id VARCHAR(36) NOT NULL, " + fields
                + ", FOREIGN KEY(island_id) REFERENCES " + islands + "(id) ON DELETE CASCADE)";
    }

    private static String index(String table, String fields) {
        String safe = fields.replaceAll("[^a-zA-Z0-9_]", "_");
        return "CREATE INDEX idx_" + Integer.toUnsignedString(table.hashCode(), 36) + "_" + safe + " ON " + table + "(" + fields + ")";
    }

    public String upsertPlayer() {
        return switch (db.dialect()) {
            case MARIADB -> "INSERT INTO " + players + " (" + PLAYER_COLUMNS + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)"
                    + " ON DUPLICATE KEY UPDATE last_name=VALUES(last_name),last_name_lower=VALUES(last_name_lower),"
                    + "is_mode=VALUES(is_mode),border_color=VALUES(border_color),flight=VALUES(flight),"
                    + "create_until=VALUES(create_until),reset_until=VALUES(reset_until),resets=VALUES(resets),"
                    + "uses_blob=VALUES(uses_blob),pending=VALUES(pending),clear_pending=VALUES(clear_pending),evict_pending=VALUES(evict_pending)";
            case SQLITE, POSTGRESQL -> "INSERT INTO " + players + " (" + PLAYER_COLUMNS + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)"
                    + " ON CONFLICT(player_uuid) DO UPDATE SET last_name=excluded.last_name,last_name_lower=excluded.last_name_lower,"
                    + "is_mode=excluded.is_mode,border_color=excluded.border_color,flight=excluded.flight,"
                    + "create_until=excluded.create_until,reset_until=excluded.reset_until,resets=excluded.resets,"
                    + "uses_blob=excluded.uses_blob,pending=excluded.pending,clear_pending=excluded.clear_pending,evict_pending=excluded.evict_pending";
        };
    }

    public String upsertStat() {
        return switch (db.dialect()) {
            case MARIADB -> "INSERT INTO " + stats + " (player_uuid,stat_key,stat_value) VALUES(?,?,?)"
                    + " ON DUPLICATE KEY UPDATE stat_value=stat_value+VALUES(stat_value)";
            case SQLITE, POSTGRESQL -> "INSERT INTO " + stats + " (player_uuid,stat_key,stat_value) VALUES(?,?,?)"
                    + " ON CONFLICT(player_uuid,stat_key) DO UPDATE SET stat_value=" + stats + ".stat_value+excluded.stat_value";
        };
    }

    public String rowLock() {
        return db.dialect() == SqlDialect.SQLITE ? "" : " FOR UPDATE";
    }
}
