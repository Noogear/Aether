package com.aether.economy.app;

import com.aether.core.db.SchemaMigration;

import java.util.List;

/** Declarative SQLite WAL schema migrations for {@code AetherEconomy} (zero {@code java.sql.*} imports). */
final class EconomyMigrations {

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
            INSERT INTO aethereco_tx_idempotency (tx_id, post_balances, ts_ms)
            VALUES (?, '', ?)
            """;

    static final List<SchemaMigration> ALL = List.of(
            new SchemaMigration(1, "init_aether_economy", List.of(
                    """
                    CREATE TABLE IF NOT EXISTS aethereco_accounts (
                        account_type  INTEGER NOT NULL,
                        owner_key     TEXT    NOT NULL,
                        currency_key  TEXT    NOT NULL,
                        balance_minor INTEGER NOT NULL,
                        updated_at_ms INTEGER NOT NULL,
                        PRIMARY KEY (account_type, owner_key, currency_key)
                    ) WITHOUT ROWID
                    """,
                    "CREATE INDEX IF NOT EXISTS idx_eco_baltop ON aethereco_accounts (account_type, currency_key, balance_minor DESC)",
                    """
                    CREATE TABLE IF NOT EXISTS aethereco_ledger (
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
                    "CREATE INDEX IF NOT EXISTS idx_ledger_owner_ts ON aethereco_ledger (account_type, owner_key, ts_ms DESC)",
                    """
                    CREATE TABLE IF NOT EXISTS aethereco_player_prefs (
                        player_uuid   TEXT    PRIMARY KEY,
                        player_name   TEXT    NOT NULL,
                        pay_blocked   INTEGER NOT NULL DEFAULT 0,
                        updated_at_ms INTEGER NOT NULL
                    ) WITHOUT ROWID
                    """,
                    "CREATE INDEX IF NOT EXISTS idx_prefs_lower_name ON aethereco_player_prefs (LOWER(player_name))",
                    """
                    CREATE TABLE IF NOT EXISTS aethereco_tx_idempotency (
                        tx_id         TEXT    PRIMARY KEY,
                        post_balances TEXT    NOT NULL,
                        ts_ms         INTEGER NOT NULL
                    ) WITHOUT ROWID
                    """
            )),
            new SchemaMigration(2, "ledger_flush_receipt", List.of(
                    "CREATE TABLE aethereco_flush (slot INTEGER PRIMARY KEY, token TEXT NOT NULL)"
            )),
            new SchemaMigration(3, "receipt_preload_order", List.of(
                    "CREATE INDEX IF NOT EXISTS idx_eco_receipts_ts ON aethereco_tx_idempotency (ts_ms DESC)"
            )),
            new SchemaMigration(4, "receipt_legs", List.of(
                    "CREATE INDEX IF NOT EXISTS idx_ledger_tx ON aethereco_ledger (tx_id, seq_id)"
            ))
    );

    private EconomyMigrations() {}
}
