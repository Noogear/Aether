package com.aether.sky.addon.warps;

import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlDialect;
import com.aether.sky.api.storage.IslandSpotColumns;

import java.util.List;

final class WarpSchema {
    private WarpSchema() {}

    static void migrate(SharedDatabaseRegistry.Handle db, String table, String stars) {
        String labelKey = db.pool().dialect() == SqlDialect.MARIADB
                ? "VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL"
                : "VARCHAR(128) NOT NULL";
        db.pool().migrate("aether_sky_warps", List.of(new SchemaMigration(1, "Warp plaza", List.of(
                "CREATE TABLE " + table + "(id VARCHAR(36) PRIMARY KEY,island_id VARCHAR(36) NOT NULL," + IslandSpotColumns.DDL
                        + ",label VARCHAR(64) NOT NULL,category VARCHAR(32) NOT NULL,price BIGINT NOT NULL,secret_hash VARCHAR(160) NOT NULL,"
                        + "allow_ids TEXT NOT NULL,locked_until BIGINT NOT NULL,promoted_until BIGINT NOT NULL,revision BIGINT NOT NULL,"
                        + "visits BIGINT NOT NULL,created_at BIGINT NOT NULL,description VARCHAR(768) NOT NULL DEFAULT '',"
                        + "icon_spec VARCHAR(128) NOT NULL DEFAULT '',published INT NOT NULL DEFAULT 1,whitelist INT NOT NULL DEFAULT 0,"
                        + "locked INT NOT NULL DEFAULT 0,label_key " + labelKey + ",FOREIGN KEY(island_id) REFERENCES "
                        + db.table("sky_islands") + "(id) ON DELETE CASCADE)",
                "CREATE INDEX " + table + "_island ON " + table + "(island_id)",
                "CREATE UNIQUE INDEX " + table + "_label ON " + table + "(island_id,label_key)",
                "CREATE TABLE " + stars + "(player_id VARCHAR(36) NOT NULL,warp_id VARCHAR(36) NOT NULL,PRIMARY KEY(player_id,warp_id),"
                        + "FOREIGN KEY(warp_id) REFERENCES " + table + "(id) ON DELETE CASCADE)",
                "CREATE INDEX " + stars + "_warp ON " + stars + "(warp_id)",
                "CREATE TABLE " + db.table("sky_warp_payouts")
                        + "(tx VARCHAR(36) PRIMARY KEY,island VARCHAR(36) NOT NULL,owner_id VARCHAR(36) NOT NULL,"
                        + "actor VARCHAR(36) NOT NULL,coin VARCHAR(64) NOT NULL,fee BIGINT NOT NULL,tax INT NOT NULL,arrived INT NOT NULL,"
                        + "charge_id VARCHAR(36) NOT NULL,pay_bank INT NOT NULL DEFAULT 1)"))));
    }
}
