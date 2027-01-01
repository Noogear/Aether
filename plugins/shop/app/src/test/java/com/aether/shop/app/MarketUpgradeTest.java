package com.aether.shop.app;

import com.aether.core.config.ConfigHandle;
import com.aether.core.config.YamlSync;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencyRegistry;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.player.ItemTransferLedger;
import com.aether.shop.api.MarketQuote.Side;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class MarketUpgradeTest {
    @TempDir Path dir;

    @Test void idempotentMigrationPreservesPendingDeliveryAndStockAccounting() {
        var buyer = UUID.randomUUID();
        var op = UUID.randomUUID();
        try (var io = new BackgroundIoExecutor("upgrade", 1);
             var db = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("shop.db"), "shop"), io)) {
            var shop = new ShopDatabase(db);
            var items = shop.migrate();
            var ticket = db.writeTransaction(s -> {
                var item = items.issueReady(s, buyer, op.toString(), "purchase", "3:snapshot");
                s.execute("INSERT INTO shop_stock(pool_id,available,held,revision,bought,sold,price_offset,price_ms) VALUES('pool',17,3,1,3,0,0,0)");
                s.update("""
                        INSERT INTO shop_tx_intents(op_id,ledger_tx_id,refund_tx_id,kind,player_uuid,product_id,
                          expected_version,funding,item_sample_b64,quantity,delivery_ticket_id,state,updated_ms,plan_id)
                        VALUES(?,?,?,'BUY',?,'stone','v1','ROUTED','snapshot',3,?,'SETTLED',?,'direct')
                        """, p -> p.setString(1, op.toString()).setString(2, UUID.randomUUID().toString())
                        .setString(3, UUID.randomUUID().toString()).setString(4, buyer.toString())
                        .setString(5, item.toString()).setLong(6, System.currentTimeMillis()));
                s.update("INSERT INTO shop_moves(op_id,pool_id,units) VALUES(?,'pool',3)",
                        p -> p.setString(1, op.toString()));
                return item;
            });
            var migrated = shop.migrate();
            var journal = new ShopJournal(db, migrated, new WorthIndex());
            assertEquals(3L, db.read(s -> MarketResources.read(s, "pool", 0)).held());
            assertEquals(3L, db.read(s -> MarketResources.read(s, "pool", 0)).bought());
            assertEquals(ticket, migrated.readyForOwner(buyer).join().getFirst().id());
            assertEquals("3:snapshot", migrated.readyForOwner(buyer).join().getFirst().payload());
            assertTrue(migrated.transition(ticket, ItemTransferLedger.State.READY, ItemTransferLedger.State.GIVING, "buyer").join());
            assertTrue(journal.delivery(ticket, "buyer", true));
            assertEquals(0L, db.read(s -> MarketResources.read(s, "pool", 0)).held());
            assertEquals(17L, db.read(s -> MarketResources.read(s, "pool", 0)).available());
            assertTrue(migrated.readyForOwner(buyer).join().isEmpty());
        }
    }

    @Test void invalidCandidateKeepsSameEpochAndValidRollbackRestoresExactPreviousTerms() throws Exception {
        var coin = new CurrencySpec(CurrencyId.COINS, Component.empty(), "$", 2,
                new CurrencySpec.Rules(0, 100000, true, true, 0, true));
        var registry = new CurrencyRegistry(List.of(coin));
        var file = dir.resolve("products.yml");
        var original = """
                stone:
                  item: STONE
                  pool: stock
                  initial-stock: 10
                  funding: ROUTED
                  buy: {coins: 50}
                  sell: {coins: 10}
                  tax-ppm: 0
                """;
        Files.writeString(file, original);
        var handle = ConfigHandle.ofCodec("products", file, ShopCatalog.codec(registry)).syncMode(YamlSync.SyncMode.NONE).build();
        var first = handle.get();
        Files.writeString(file, original.replace("coins: 50", "coins: 1"));
        assertThrows(IllegalArgumentException.class, handle::prepareReload);
        assertSame(first, handle.get());
        var lower = AdminShopEditor.replace(original, new AdminShopEditor.Change("stone", Side.BUY, "coins", 30), registry);
        Files.writeString(file, lower);
        var prepared = handle.prepareReload();
        assertSame(first, handle.get());
        prepared.commit();
        assertNotEquals(first.epoch(), handle.get().epoch());
        assertEquals(30, handle.get().products().get("stone").source().buy().get("coins"));
        assertEquals(50, first.products().get("stone").source().buy().get("coins"));
        prepared.rollback();
        assertSame(first, handle.get());
    }
}
