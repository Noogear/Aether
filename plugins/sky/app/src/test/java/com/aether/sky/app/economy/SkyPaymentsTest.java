package com.aether.sky.app.economy;

import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class SkyPaymentsTest {
    @Test
    void onlyUndeliveredPurchasesCanBeRefunded(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        try (var io = new com.aether.core.exec.BackgroundIoExecutor("purchases", 2);
             var db = new com.aether.core.db.DatabasePool(com.aether.core.db.DatabaseConfig.sqlite(dir.resolve("shop.db"), "sky"), io)) {
            var schema = new com.aether.sky.app.storage.SkySchema(db);
            schema.migrate();
            var row = SkyPayments.PendingRefund.create(UUID.randomUUID(), UUID.randomUUID(), CurrencyId.COINS);
            row.prepare(schema, "upgrade/size").join();
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> {
                row.delivered(schema, s);
                throw new IllegalStateException("tier rejected");
            }));
            assertTrue(row.transition(schema, "REFUND").join());
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> row.delivered(schema, s)));

            var success = SkyPayments.PendingRefund.create(UUID.randomUUID(), UUID.randomUUID(), CurrencyId.COINS);
            success.prepare(schema, "promote").join();
            db.writeTransactionVoid(s -> success.delivered(schema, s));
            assertFalse(success.transition(schema, "REFUND").join());
        }
    }

    @Test
    void refundRecoveryRequiresTheOriginalDurableExpenseAndStableReversalId() {
        UUID tx = UUID.randomUUID(), player = UUID.randomUUID();
        UUID refund = UUID.nameUUIDFromBytes(("sky-refund/" + tx).getBytes(StandardCharsets.UTF_8));
        var coin = CurrencyId.COINS;
        var island = AccountId.island(UUID.randomUUID());
        var pending = new SkyPayments.PendingRefund("refund/" + tx, refund.toString(), player.toString(), coin.code(), "2026-12-26");
        var deltas = Map.of(new BalanceKey(island, coin), -70L,
                new BalanceKey(AccountId.player(player), coin), -30L, new BalanceKey(AccountId.SYSTEM_SINK, coin), 100L);
        assertThrows(IllegalStateException.class, () -> pending.recover(null, 1_000L));
        assertThrows(IllegalStateException.class, () -> pending.recover(
                new TransferResult.Committed(UUID.randomUUID(), Map.of(), true, deltas), 1_000L));
        var paid = new TransferResult.Committed(tx, Map.of(), true, deltas);
        var receipt = pending.recover(paid, 1_000L);
        assertEquals(70L, receipt.islandRefundMinor());
        assertEquals(refund, receipt.reversal().txId());
        assertEquals(receipt, pending.recover(paid, 1_000L));
        for (var leg : receipt.reversal().legs()) {
            assertEquals(-deltas.get(new BalanceKey(leg.account(), leg.currency())), leg.deltaMinor());
        }
        var malformed = new java.util.HashMap<>(deltas);
        malformed.put(new BalanceKey(AccountId.SYSTEM_TAX, coin), 10L);
        assertThrows(IllegalStateException.class, () -> pending.recover(
                new TransferResult.Committed(tx, Map.of(), true, malformed), 1_000L));
        var other = new SkyPayments.PendingRefund(pending.key(), UUID.randomUUID().toString(),
                player.toString(), coin.code(), pending.day());
        assertThrows(IllegalStateException.class, () -> other.recover(paid, 1_000L));
    }
}
