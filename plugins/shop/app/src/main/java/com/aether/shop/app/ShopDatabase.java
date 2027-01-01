package com.aether.shop.app;

import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SchemaMigration;
import com.aether.core.db.SharedDatabaseRegistry;
import com.aether.core.db.SqlSession;
import com.aether.core.kernel.ResourceScope.Registration;
import com.aether.gameplay.player.ItemTransferLedger;

import java.util.ArrayList;
import java.util.List;

/** Shop 只有一个 SQLite 写入域。跨库恢复使用经济回执，禁止独立回放单个业务表。 */
record ShopDatabase(DatabasePool pool) implements SharedDatabaseRegistry.Handle {
    @Override public String table(String logicalName) {
        DatabaseConfig.validateIdentifier(logicalName);
        return logicalName;
    }

    @Override public Registration registerTable(String table, List<String> dependencies, SqlSession.SqlVoidWork loader) {
        throw new UnsupportedOperationException("Shop tables must be restored with the ledger offline");
    }

    ItemTransferLedger migrate() {
        var items = new ItemTransferLedger(pool, "shop_items");
        pool.migrate("shop", List.of(schema(items)));
        return items;
    }

    static SchemaMigration schema(ItemTransferLedger items) {
        var ddl = new ArrayList<>(items.schemaDdl());
        ddl.addAll(intentDdl());
        ddl.addAll(escrowDdl());
        ddl.addAll(MarketResources.ddl());
        ddl.addAll(OrderJournal.ddl());
        ddl.addAll(ShopRewards.ddl());
        ddl.addAll(ContainerJournal.ddl());
        ddl.addAll(Favorites.ddl());
        return new SchemaMigration(1, "Consolidated shop schema", ddl);
    }

    private static List<String> intentDdl() {
        return List.of("""
                CREATE TABLE shop_tx_intents (
                  op_id TEXT PRIMARY KEY, ledger_tx_id TEXT NOT NULL UNIQUE, refund_tx_id TEXT NOT NULL UNIQUE,
                  kind TEXT NOT NULL, player_uuid TEXT NOT NULL, island_id TEXT, product_id TEXT NOT NULL,
                  expected_version TEXT NOT NULL, funding TEXT NOT NULL, item_sample_b64 TEXT NOT NULL,
                  quantity INTEGER NOT NULL CHECK(quantity > 0), withdrawal_ticket_id TEXT UNIQUE,
                  delivery_ticket_id TEXT UNIQUE, state TEXT NOT NULL, updated_ms INTEGER NOT NULL,
                  settled_ms INTEGER, reviewer TEXT, plan_id TEXT)
                """,
                "CREATE INDEX shop_states ON shop_tx_intents(state, op_id)",
                "CREATE INDEX shop_recent ON shop_tx_intents(settled_ms)",
                """
                CREATE TABLE shop_prices (
                  op_id TEXT NOT NULL REFERENCES shop_tx_intents(op_id), currency TEXT NOT NULL,
                  total INTEGER NOT NULL CHECK(total > 0), PRIMARY KEY(op_id, currency))
                """, """
                CREATE TABLE shop_postings (
                  op_id TEXT NOT NULL REFERENCES shop_tx_intents(op_id), account_type INTEGER NOT NULL,
                  owner_key TEXT NOT NULL, currency TEXT NOT NULL, delta INTEGER NOT NULL,
                  PRIMARY KEY(op_id, account_type, owner_key, currency))
                """);
    }

    private static List<String> escrowDdl() {
        return List.of("""
                CREATE TABLE shop_escrow_journal (
                  op_id TEXT PRIMARY KEY, ledger_tx_id TEXT NOT NULL UNIQUE, escrow_account TEXT NOT NULL,
                  order_id TEXT NOT NULL, order_seq INTEGER NOT NULL, currency_code TEXT NOT NULL,
                  delta_minor INTEGER NOT NULL, state TEXT NOT NULL, created_ms INTEGER NOT NULL,
                  kind TEXT NOT NULL, party TEXT NOT NULL, tax_minor INTEGER NOT NULL,
                  prior_bidder TEXT, prior_bid INTEGER NOT NULL DEFAULT 0, seller TEXT,
                  gross INTEGER NOT NULL CHECK(gross > 0))
                """, """
                CREATE UNIQUE INDEX shop_escrow_seq ON shop_escrow_journal(escrow_account, order_id, order_seq)
                WHERE state <> 'REJECTED'
                """,
                "CREATE INDEX shop_escrow_pending ON shop_escrow_journal(state, op_id)",
                """
                CREATE TABLE shop_fee_journal (
                  op_id TEXT PRIMARY KEY, ledger_tx_id TEXT NOT NULL UNIQUE, escrow_account TEXT NOT NULL,
                  order_id TEXT NOT NULL, currency_code TEXT NOT NULL, payer TEXT NOT NULL,
                  amount_minor INTEGER NOT NULL CHECK(amount_minor > 0), state TEXT NOT NULL,
                  created_ms INTEGER NOT NULL)
                """,
                "CREATE INDEX shop_fee_pending ON shop_fee_journal(state, op_id)");
    }
}
