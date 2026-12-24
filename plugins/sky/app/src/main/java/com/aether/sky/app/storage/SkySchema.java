package com.aether.sky.app.storage;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlDialect;

import java.util.List;

/** Resolves the island table names and applies versioned migrations. */
public final class SkySchema {
    public final String permissions, templates, grid, recycled, islands, roles, members, coops, bans, meta, players, audit, system;
    public final DatabasePool db;

    public SkySchema(DatabasePool db) {
        this.db = db;
        permissions = table("sky_permission_registry");
        templates = table("sky_permission_templates");
        grid = table("sky_grid_state");
        recycled = table("sky_recycled_slots");
        islands = table("sky_islands");
        roles = table("sky_island_roles");
        members = table("sky_island_members");
        coops = table("sky_island_coops");
        bans = table("sky_island_bans");
        meta = table("sky_island_meta");
        players = table("sky_players");
        audit = table("sky_audit_log");
        system = table("sky_system_meta");
    }

    private final java.util.Set<String> extensions = new java.util.LinkedHashSet<>();

    public synchronized String extension(String logicalName) {
        if (!logicalName.matches("sky_[a-z_]{1,48}")) throw new IllegalArgumentException(logicalName);
        String physical = table(logicalName);
        if (!all().contains(physical)) extensions.add(physical);
        return physical;
    }

    public synchronized List<String> archiveTables() {
        var result = new java.util.ArrayList<>(all());
        extensions.stream().sorted(java.util.Comparator.comparing((String t) -> t.equals(table("sky_warp_favorites")))
                .thenComparing(java.util.function.Function.identity())).forEach(result::add);
        return List.copyOf(result);
    }

    private String table(String name) {
        return db.tables().getOrDefault(name, name);
    }

    public List<String> all() {
        return List.of(permissions, templates, grid, recycled, islands, roles, members, coops, bans, meta, players, audit, system);
    }

    public void migrate() {
        if (all().stream().distinct().count() != 13) throw new IllegalArgumentException("Duplicate Sky table names");
        String binary = switch (db.dialect()) {
            case POSTGRESQL -> "BYTEA";
            case MARIADB -> "LONGBLOB";
            case SQLITE -> "BLOB";
        };
        db.migrate("aether_sky_v3", List.of(new SchemaMigration(1, "Island lifecycle and player state", List.of(
                "CREATE TABLE " + permissions + " (kind VARCHAR(20), key_str VARCHAR(128) NOT NULL UNIQUE, parent_key VARCHAR(128) NOT NULL, id INT NOT NULL UNIQUE, PRIMARY KEY(kind,key_str))",
                "CREATE TABLE " + templates + " (id VARCHAR(128) PRIMARY KEY, scope VARCHAR(20), source VARCHAR(64), entries_bits " + binary + " NOT NULL)",
                "CREATE TABLE " + grid + " (game_mode VARCHAR(64) PRIMARY KEY, next_spiral_index BIGINT NOT NULL, spacing INT NOT NULL)",
                "CREATE TABLE " + recycled + " (game_mode VARCHAR(64), spiral_index BIGINT, dirty_chunks_blob " + binary +
                        ", dirty_biomes " + binary + ", drain_lease_until BIGINT NOT NULL, PRIMARY KEY(game_mode,spiral_index))",
                islandTable(binary), child(roles, "role_id VARCHAR(64), priority INT NOT NULL, override_bits " + binary +
                        " NOT NULL, template_id VARCHAR(128), binding_mode VARCHAR(16) NOT NULL, PRIMARY KEY(island_id,role_id), FOREIGN KEY(template_id) REFERENCES " + templates + "(id) ON DELETE SET NULL"),
                child(members, "player_uuid VARCHAR(36), active_member_lock VARCHAR(36) UNIQUE, role_id VARCHAR(64) NOT NULL, override_bits " + binary +
                        " NOT NULL, PRIMARY KEY(island_id,player_uuid), CHECK(active_member_lock IS NULL OR active_member_lock=player_uuid)"),
                child(coops, "player_uuid VARCHAR(36), expires_at BIGINT NOT NULL, until_logout INT NOT NULL, role_id VARCHAR(64), PRIMARY KEY(island_id,player_uuid)"),
                child(bans, "player_uuid VARCHAR(36), PRIMARY KEY(island_id,player_uuid)"),
                child(meta, "meta_key VARCHAR(128), meta_value TEXT NOT NULL, PRIMARY KEY(island_id,meta_key)"),
                playerTable(),
                "CREATE TABLE " + audit + " (id VARCHAR(36) PRIMARY KEY, island_id VARCHAR(36), actor_uuid VARCHAR(36), action VARCHAR(64), detail TEXT, created_at BIGINT NOT NULL)",
                "CREATE TABLE " + system + " (meta_key VARCHAR(128) PRIMARY KEY, meta_value TEXT NOT NULL)",
                index(islands, "owner_uuid"), index(islands, "status"), index(coops, "player_uuid"), index(coops, "expires_at"),
                index(players, "last_name"), index(audit, "created_at"), index(recycled, "drain_lease_until"),
                "CREATE INDEX sky_audit_island_time ON " + audit + "(island_id,created_at DESC)"
        ))));
    }

    private String islandTable(String binary) {
        return "CREATE TABLE " + islands + " (id VARCHAR(36) PRIMARY KEY, owner_uuid VARCHAR(36) NOT NULL, name VARCHAR(96) NOT NULL," +
                " game_mode VARCHAR(64) NOT NULL, grid_x INT NOT NULL, grid_z INT NOT NULL, spiral_index BIGINT NOT NULL," +
                " size_chunks INT NOT NULL CHECK(size_chunks>0), status VARCHAR(20) NOT NULL, version BIGINT NOT NULL, preset_id VARCHAR(32)," +
                " blueprint VARCHAR(64) NOT NULL, locked INT NOT NULL, homes_blob " + binary + ", visitor_bits " + binary +
                " NOT NULL, rule_bits " + binary + " NOT NULL, dirty_chunks_blob " + binary + ", dirty_biomes " + binary + ", created_at BIGINT NOT NULL," +
                " UNIQUE(game_mode,grid_x,grid_z), UNIQUE(game_mode,spiral_index))";
    }

    private String playerTable() {
        return "CREATE TABLE " + players + " (player_uuid VARCHAR(36) PRIMARY KEY, last_name VARCHAR(64), language VARCHAR(16)," +
                " is_mode VARCHAR(12), border_color VARCHAR(12), flight INT, create_until BIGINT, reset_until BIGINT, resets INT," +
                " pending TEXT, clear_pending INT, evict_pending VARCHAR(36), uses_blob TEXT)";
    }

    private String child(String table, String fields) {
        return "CREATE TABLE " + table + " (island_id VARCHAR(36) NOT NULL, " + fields +
                ", FOREIGN KEY(island_id) REFERENCES " + islands + "(id) ON DELETE CASCADE)";
    }

    private static String index(String table, String field) {
        return "CREATE INDEX idx_" + Integer.toUnsignedString(table.hashCode(), 36) + "_" + field + " ON " + table + "(" + field + ")";
    }

    public String rowLock() {
        return db.dialect() == SqlDialect.SQLITE ? "" : " FOR UPDATE";
    }
}
