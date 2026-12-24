package com.aether.pets.app.storage;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlDialect;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.pets.app.config.PetsConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * Cross-dialect SQL schema migrations and parameterized statements for {@code AetherPets}.
 */
final class PetMigrations {

    static final String SELECT_USER_SQL = """
            SELECT username, selected_pet, enabled, nickname, nickname_visible,
                   random_on_respawn, pet_mode, hide_others
            FROM %1$s
            WHERE player_uuid = ?
            """;

    static final String SELECT_EQUIPMENT_SQL = """
            SELECT pet_id, slot_key, item_base64, withdrawn, material
            FROM %2$s
            WHERE player_uuid = ?
            """;

    static final String DELETE_EQUIPMENT_SQL = "DELETE FROM %2$s WHERE player_uuid = ?";

    static final String INSERT_EQUIPMENT_SQL = """
            INSERT INTO %2$s (player_uuid, pet_id, slot_key, item_base64, withdrawn, material)
            VALUES (?, ?, ?, ?, ?, ?)
            """;

    private static final String LOCK_USER_SQL = "SELECT player_uuid FROM %1$s WHERE player_uuid = ? FOR UPDATE";

    private static final String INSERT_USER_ANCHOR_PG = """
            INSERT INTO %1$s (
                player_uuid, username, selected_pet, enabled, nickname,
                nickname_visible, random_on_respawn, pet_mode, hide_others, updated_at_ms
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(player_uuid) DO NOTHING
            """;

    private static final String INSERT_USER_ANCHOR_MARIADB = """
            INSERT IGNORE INTO %1$s (
                player_uuid, username, selected_pet, enabled, nickname,
                nickname_visible, random_on_respawn, pet_mode, hide_others, updated_at_ms
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String UPSERT_USER_CONFLICT = """
            INSERT INTO %1$s (
                player_uuid, username, selected_pet, enabled, nickname,
                nickname_visible, random_on_respawn, pet_mode, hide_others, updated_at_ms
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(player_uuid) DO UPDATE SET
                username = excluded.username,
                selected_pet = excluded.selected_pet,
                enabled = excluded.enabled,
                nickname = excluded.nickname,
                nickname_visible = excluded.nickname_visible,
                random_on_respawn = excluded.random_on_respawn,
                pet_mode = excluded.pet_mode,
                hide_others = excluded.hide_others,
                updated_at_ms = excluded.updated_at_ms
            """;

    private static final String UPSERT_USER_MARIADB = """
            INSERT INTO %1$s (
                player_uuid, username, selected_pet, enabled, nickname,
                nickname_visible, random_on_respawn, pet_mode, hide_others, updated_at_ms
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
                username = VALUES(username),
                selected_pet = VALUES(selected_pet),
                enabled = VALUES(enabled),
                nickname = VALUES(nickname),
                nickname_visible = VALUES(nickname_visible),
                random_on_respawn = VALUES(random_on_respawn),
                pet_mode = VALUES(pet_mode),
                hide_others = VALUES(hide_others),
                updated_at_ms = VALUES(updated_at_ms)
            """;

    private static final List<String> SCHEMA = List.of(
            """
            CREATE TABLE IF NOT EXISTS %1$s (
                player_uuid       VARCHAR(36)  NOT NULL PRIMARY KEY,
                username          VARCHAR(32)  NOT NULL,
                selected_pet      VARCHAR(128) NOT NULL,
                enabled           BOOLEAN      NOT NULL,
                nickname          TEXT,
                nickname_visible  BOOLEAN      NOT NULL,
                random_on_respawn BOOLEAN      NOT NULL,
                pet_mode          VARCHAR(24)  NOT NULL,
                hide_others       BOOLEAN      NOT NULL,
                updated_at_ms     BIGINT       NOT NULL
            )
            """,
            """
            CREATE TABLE IF NOT EXISTS %2$s (
                player_uuid VARCHAR(36)  NOT NULL,
                pet_id      VARCHAR(128) NOT NULL,
                slot_key    VARCHAR(32)  NOT NULL,
                withdrawn   BOOLEAN      NOT NULL,
                material    VARCHAR(128) NOT NULL,
                item_base64 %3$s         NOT NULL,
                PRIMARY KEY (player_uuid, pet_id, slot_key)
            )
            """
    );

    private final String users;
    private final String equipment;
    private final SqlDialect dialect;
    final String operationsTable;
    final String namespace;
    final String selectUser;
    final String selectEquipment;
    final String deleteEquipment;
    final String insertEquipment;
    final String upsertUser;
    final String insertUserAnchor;
    final String lockUser;

    PetMigrations(DatabasePool pool) {
        dialect = pool.dialect();
        var names = PetsConfig.tableNames(pool.tables());
        namespace = "pets/" + String.join("/", names);
        users = quote(names.get(0));
        equipment = quote(names.get(1));
        operationsTable = names.get(2);
        selectUser = sql(SELECT_USER_SQL);
        selectEquipment = sql(SELECT_EQUIPMENT_SQL);
        deleteEquipment = sql(DELETE_EQUIPMENT_SQL);
        insertEquipment = sql(INSERT_EQUIPMENT_SQL);
        upsertUser = sql(dialect == SqlDialect.MARIADB ? UPSERT_USER_MARIADB : UPSERT_USER_CONFLICT);
        insertUserAnchor = sql(dialect == SqlDialect.MARIADB ? INSERT_USER_ANCHOR_MARIADB : INSERT_USER_ANCHOR_PG);
        lockUser = sql(LOCK_USER_SQL);
    }

    private String quote(String name) {
        String q = dialect == SqlDialect.MARIADB ? "`" : "\"";
        return q + name + q;
    }

    String sql(String template) {
        return template.formatted(users, equipment, dialect == SqlDialect.MARIADB ? "LONGTEXT" : "TEXT");
    }

    void migrate(DatabasePool pool, ItemTransferLedger ledger) {
        var statements = new ArrayList<String>();
        for (var ddl : SCHEMA) {
            statements.add(sql(ddl));
        }
        statements.addAll(ledger.schemaDdl());
        pool.migrate(namespace, List.of(new SchemaMigration(1, "create_pet_storage", statements)));
        ledger.freezeInFlightOnStartup();
    }
}
