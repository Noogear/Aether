package com.aether.economy.app;

import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;

import java.util.List;

/** Initial SQLite WAL schema for {@code AetherEconomy} (zero {@code java.sql.*} imports). */
final class EconomySchema {

    static final String UPSERT_ACCOUNT_SQL = """
            INSERT INTO aethereco_accounts (account_type, owner_key, currency_key, balance_minor, updated_at_ms)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(account_type, owner_key, currency_key)
            DO UPDATE SET balance_minor = excluded.balance_minor, updated_at_ms = excluded.updated_at_ms
            """;

    static final String INSERT_LEDGER_SQL = """
            INSERT INTO aethereco_ledger
            (tx_id, ts_ms, channel, account_type, owner_key, currency_key, delta_minor, balance_after, actor_uuid, note)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    static final String UPSERT_PLAYER_PREF_SQL = """
            INSERT INTO aethereco_player_prefs (player_uuid, player_name, pay_blocked, updated_at_ms)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(player_uuid)
            DO UPDATE SET player_name = excluded.player_name, pay_blocked = excluded.pay_blocked,
                          updated_at_ms = excluded.updated_at_ms
            """;

    static final String INSERT_IDEMPOTENCY_SQL = """
            INSERT INTO aethereco_tx_idempotency (tx_id, ts_ms)
            VALUES (?, ?)
            """;

    static void initialize(DatabasePool pool) {
        pool.migrate("aether_economy_ledger", DDL);
    }

    private static final List<SchemaMigration> DDL = List.of(
            new SchemaMigration(1, "init_aether_economy", List.of(
                    """
                    CREATE TABLE aethereco_accounts (
                        account_type  INTEGER NOT NULL,
                        owner_key     TEXT    NOT NULL,
                        currency_key  TEXT    NOT NULL,
                        balance_minor INTEGER NOT NULL,
                        updated_at_ms INTEGER NOT NULL,
                        PRIMARY KEY (account_type, owner_key, currency_key)
                    ) WITHOUT ROWID
                    """,
                    "CREATE INDEX idx_eco_baltop ON aethereco_accounts (account_type, currency_key, balance_minor DESC)",
                    """
                    CREATE TABLE aethereco_ledger (
                        seq_id        INTEGER PRIMARY KEY AUTOINCREMENT,
                        tx_id         TEXT    NOT NULL,
                        ts_ms         INTEGER NOT NULL,
                        channel       INTEGER NOT NULL,
                        account_type  INTEGER NOT NULL,
                        owner_key     TEXT    NOT NULL,
                        currency_key  TEXT    NOT NULL,
                        delta_minor   INTEGER NOT NULL,
                        balance_after INTEGER NOT NULL,
                        actor_uuid    TEXT,
                        note          TEXT    NOT NULL
                    )
                    """,
                    "CREATE INDEX idx_ledger_owner_ts ON aethereco_ledger (account_type, owner_key, ts_ms DESC)",
                    """
                    CREATE TABLE aethereco_player_prefs (
                        player_uuid   TEXT    PRIMARY KEY,
                        player_name   TEXT    NOT NULL,
                        pay_blocked   INTEGER NOT NULL DEFAULT 0,
                        updated_at_ms INTEGER NOT NULL
                    ) WITHOUT ROWID
                    """,
                    "CREATE INDEX idx_prefs_lower_name ON aethereco_player_prefs (LOWER(player_name))",
                    """
                    CREATE TABLE aethereco_tx_idempotency (
                        tx_id         TEXT    PRIMARY KEY,
                        ts_ms         INTEGER NOT NULL
                    ) WITHOUT ROWID
                    """,
                    "CREATE TABLE aethereco_flush (slot INTEGER PRIMARY KEY, token TEXT NOT NULL)",
                    "CREATE INDEX idx_eco_receipts_ts ON aethereco_tx_idempotency (ts_ms DESC)",
                    "CREATE INDEX idx_ledger_tx ON aethereco_ledger (tx_id, seq_id)"
            ))
    );

    private EconomySchema() {}
}
