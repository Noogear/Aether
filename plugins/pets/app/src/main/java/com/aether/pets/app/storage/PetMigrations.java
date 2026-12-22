package com.aether.pets.app.storage;

import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SqlDialect;

import java.util.List;

/**
 * Cross-dialect SQL schema migrations and parameterized statements for {@code AetherPets}.
 */
final class PetMigrations {

    static final String SELECT_USER_SQL = """
            SELECT username, selected_pet, enabled, nickname, nickname_visible,
                   random_on_respawn, pet_mode, hide_others
            FROM aetherpets_users
            WHERE player_uuid = ?
            """;

    static final String SELECT_EQUIPMENT_SQL = """
            SELECT slot_key, item_base64
            FROM aetherpets_equipment
            WHERE player_uuid = ?
            """;

    static final String DELETE_EQUIPMENT_SQL = "DELETE FROM aetherpets_equipment WHERE player_uuid = ?";

    static final String INSERT_EQUIPMENT_SQL = """
            INSERT INTO aetherpets_equipment (player_uuid, slot_key, item_base64)
            VALUES (?, ?, ?)
            """;

    private static final String UPSERT_USER_CONFLICT = """
            INSERT INTO aetherpets_users (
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
            INSERT INTO aetherpets_users (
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

    static final List<SchemaMigration> ALL = List.of(
            new SchemaMigration(1, "init_aether_pets_v3", List.of(
                    """
                    CREATE TABLE IF NOT EXISTS aetherpets_users (
                        player_uuid       VARCHAR(36)  NOT NULL PRIMARY KEY,
                        username          VARCHAR(32)  NOT NULL,
                        selected_pet      VARCHAR(64)  NOT NULL,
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
                    CREATE TABLE IF NOT EXISTS aetherpets_equipment (
                        player_uuid VARCHAR(36)  NOT NULL,
                        slot_key    VARCHAR(128) NOT NULL,
                        item_base64 TEXT         NOT NULL,
                        PRIMARY KEY (player_uuid, slot_key)
                    )
                    """
            ))
    );

    private PetMigrations() {}

    static String upsertUserSql(SqlDialect dialect) {
        return dialect == SqlDialect.MARIADB ? UPSERT_USER_MARIADB : UPSERT_USER_CONFLICT;
    }
}
