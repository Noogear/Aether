package com.aether.sky.app.economy;

import com.aether.core.kernel.ComponentContainer;
import com.aether.engine.runtime.AetherServiceHub;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.TransferResult.BalanceKey;
import com.aether.gameplay.economy.TransferResult;
import com.aether.sky.api.Island;
import com.aether.sky.api.IslandBankService;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class SkyPaymentsTest {
    @Test
    void onlyUndeliveredPurchasesCanBeRefunded(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        try (var io = new com.aether.core.exec.BackgroundIoExecutor("purchases", 2);
             var db = new com.aether.core.db.DatabasePool(com.aether.core.db.DatabaseConfig.sqlite(dir.resolve("shop.db"), "sky"), io);
             var retries = new com.aether.core.db.WriteBehindBatcher<Runnable>(io, 1, 1,
                     list -> list.getFirst().run(), ex -> fail(ex))) {
            var schema = new com.aether.sky.app.storage.SkySchema(db);
            schema.migrate();
            var row = ChargeIntent.create(UUID.randomUUID(), UUID.randomUUID(), CurrencyId.COINS);
            row.prepare(schema, "upgrade/size").join();
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> {
                row.delivered(schema, s);
                throw new IllegalStateException("tier rejected");
            }));
            assertTrue(row.transition(schema, "REFUND", retries).join());
            assertThrows(IllegalStateException.class, () -> db.writeTransactionVoid(s -> row.delivered(schema, s)));
            assertThrows(java.util.concurrent.CompletionException.class, () -> row.discardUnconfirmed(schema).join());
            var interrupted = ChargeIntent.create(UUID.randomUUID(), UUID.randomUUID(), CurrencyId.COINS);
            interrupted.prepare(schema, "unconfirmed").join();
            assertTrue(interrupted.transition(schema, "UNCONFIRMED", retries).join());
            interrupted.discardUnconfirmed(schema).join();
            assertFalse(interrupted.transition(schema, "REFUND", retries).join());

            var success = ChargeIntent.create(UUID.randomUUID(), UUID.randomUUID(), CurrencyId.COINS);
            success.prepare(schema, "promote").join();
            db.writeTransactionVoid(s -> success.delivered(schema, s));
            assertFalse(success.transition(schema, "REFUND", retries).join());
        }
    }

    @Test
    void knownArrivalRetriesBothSqlChangesWithoutDeliveringOrRefundingAgain(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var failed = new java.util.concurrent.CountDownLatch(1);
        try (var io = new com.aether.core.exec.BackgroundIoExecutor("arrivals", 2);
             var db = new com.aether.core.db.DatabasePool(com.aether.core.db.DatabaseConfig.sqlite(dir.resolve("arrival.db"), "sky"), io);
             var retries = new com.aether.core.db.WriteBehindBatcher<Runnable>(io, 1, 1,
                     list -> list.getFirst().run(), ex -> failed.countDown())) {
            var schema = new com.aether.sky.app.storage.SkySchema(db);
            schema.migrate();
            var row = ChargeIntent.create(UUID.randomUUID(), UUID.randomUUID(), CurrencyId.COINS);
            row.prepare(schema, "warp").join();
            assertTrue(row.transition(schema, "EXTERNAL", retries).join());
            db.writeTransactionVoid(s -> {
                s.execute("CREATE TABLE arrivals (count INTEGER)");
                s.execute("INSERT INTO arrivals VALUES(0)");
                s.execute("CREATE TRIGGER unavailable BEFORE DELETE ON " + schema.pendingRefunds
                        + " WHEN OLD.reason='warp' BEGIN SELECT RAISE(ABORT,'simulated failure'); END");
            });
            var done = row.acknowledge(schema, s -> s.execute("UPDATE arrivals SET count=count+1"), retries);
            assertTrue(failed.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(done.isDone());
            var other = ChargeIntent.create(UUID.randomUUID(), UUID.randomUUID(), CurrencyId.COINS);
            other.prepare(schema, "other").join();
            assertTrue(other.transition(schema, "EXTERNAL", retries).join());
            other.acknowledge(schema, s -> {}, retries).get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(done.isDone());
            assertThrows(java.util.concurrent.CompletionException.class, () ->
                    other.acknowledge(schema, s -> {}, retries).join());
            var none = com.aether.core.db.SqlSession.ParamBinder.NONE;
            assertEquals("EXTERNAL", db.read(s -> s.queryOne("SELECT stage FROM " + schema.pendingRefunds, none, r -> r.getString(1))));
            db.writeTransactionVoid(s -> s.execute("DROP TRIGGER unavailable"));
            done.get(6, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(Integer.valueOf(1), db.read(s -> s.queryOne("SELECT count FROM arrivals", none, r -> r.getInt(1))));
            assertFalse(row.transition(schema, "REFUND", retries).join());
        }
    }

    @Test
    void routingAndConfirmationFailuresSurviveAnUnavailableStateTable(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var failed = new java.util.concurrent.CountDownLatch(1);
        try (var io = new com.aether.core.exec.BackgroundIoExecutor("route", 2);
             var db = new com.aether.core.db.DatabasePool(com.aether.core.db.DatabaseConfig.sqlite(dir.resolve("debit.db"), "sky"), io);
             var retries = new com.aether.core.db.WriteBehindBatcher<Runnable>(io, 1, 1,
                     list -> list.getFirst().run(), ex -> failed.countDown())) {
            var schema = new com.aether.sky.app.storage.SkySchema(db);
            schema.migrate();
            var row = ChargeIntent.create(UUID.randomUUID(), UUID.randomUUID(), CurrencyId.COINS);
            row.prepare(schema, "route").join();
            db.writeTransactionVoid(s -> s.execute("CREATE TRIGGER unavailable BEFORE UPDATE ON " + schema.pendingRefunds
                    + " BEGIN SELECT RAISE(ABORT,'outage'); END"));
            var failure = new IllegalStateException("route unavailable");
            var charge = row.charge(schema, retries, () -> { throw failure; }, paid -> fail("No debit to confirm"));
            assertTrue(failed.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertFalse(charge.isDone());
            db.writeTransactionVoid(s -> s.execute("DROP TRIGGER unavailable"));
            assertSame(failure, assertThrows(java.util.concurrent.ExecutionException.class, () ->
                    charge.get(5, java.util.concurrent.TimeUnit.SECONDS)).getCause());
            row.discardUnconfirmed(schema).join();
            var paid = new TransferResult.Committed(row.chargeId(), Map.of(), false, Map.of());
            for (boolean synchronous : java.util.List.of(true, false)) {
                row.prepare(schema, "charge").join();
                var attempts = new java.util.concurrent.atomic.AtomicInteger();
                var result = row.charge(schema, retries, () -> {
                    attempts.incrementAndGet();
                    return paid;
                }, receipt -> {
                    if (synchronous) throw new IllegalStateException("rejected");
                    return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("interrupted"));
                });
                assertThrows(java.util.concurrent.CompletionException.class, result::join);
                assertEquals(1, attempts.get());
                row.discardUnconfirmed(schema).join();
            }
        }
    }

    @Test
    void refundRecoveryRequiresTheOriginalDurableExpenseAndStableReversalId() {
        UUID tx = UUID.randomUUID(), player = UUID.randomUUID();
        UUID refund = UUID.nameUUIDFromBytes(("sky-refund/" + tx).getBytes(StandardCharsets.UTF_8));
        var coin = CurrencyId.COINS;
        var island = AccountId.island(UUID.randomUUID());
        var pending = new ChargeIntent("refund/" + tx, refund.toString(), player.toString(), coin.code());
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
        var other = new ChargeIntent(pending.key(), UUID.randomUUID().toString(),
                player.toString(), coin.code());
        assertThrows(IllegalStateException.class, () -> other.recover(paid, 1_000L));
    }

    @Test
    void availableFundsAsyncCombinesWalletAndSpendableTreasury() {
        var host = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class}, (p, m, a) -> null);
        var island = new Island(UUID.randomUUID(), UUID.randomUUID(), "home",
                new Island.Area(0, 0, 32, 3, 31, 80), "classic", 1);
        UUID actor = UUID.randomUUID();
        var wallet = new AtomicLong(300L);
        var spendable = new AtomicLong(150L);
        var bankCoin = new AtomicReference<>(CurrencyId.COINS);
        var ledger = (EconomyLedgerService) Proxy.newProxyInstance(EconomyLedgerService.class.getClassLoader(),
                new Class<?>[]{EconomyLedgerService.class}, (p, m, a) -> switch (m.getName()) {
                    case "balanceAsync" -> CompletableFuture.completedFuture(wallet.get());
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        var bank = (IslandBankService) Proxy.newProxyInstance(IslandBankService.class.getClassLoader(),
                new Class<?>[]{IslandBankService.class}, (p, m, a) -> switch (m.getName()) {
                    case "currency" -> bankCoin.get();
                    case "spendableAsync" -> CompletableFuture.completedFuture(spendable.get());
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        try (var root = ComponentContainer.root("test", ex -> { throw new AssertionError(ex); })) {
            AetherServiceHub.install(host, root);
            try {
                // Without economy service installed, funds are unconstrained.
                assertEquals(0L, SkyPayments.resolveAvailableFunds(CurrencyId.COINS, actor, island).join());

                root.register(EconomyLedgerService.class, ledger);
                assertEquals(300L, SkyPayments.resolveAvailableFunds(CurrencyId.COINS, actor, island).join());

                root.register(IslandBankService.class, bank);
                assertEquals(300L, SkyPayments.resolveAvailableFunds(CurrencyId.COINS, actor, island).join());
                spendable.set(900L);
                assertEquals(900L, SkyPayments.resolveAvailableFunds(CurrencyId.COINS, actor, island).join());
                assertEquals(300L, SkyPayments.resolveAvailableFunds(CurrencyId.COINS, actor, null).join());

                bankCoin.set(CurrencyId.of("gems"));
                assertEquals(300L, SkyPayments.resolveAvailableFunds(CurrencyId.COINS, actor, island).join());
            } finally {
                AetherServiceHub.uninstall(host);
            }
        }
    }

    @Test void recoveryPagesPastBlockedRefundsWithoutReplayingLiveDeliveries(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        try (var io = new com.aether.core.exec.BackgroundIoExecutor("refund-pages", 2);
             var db = new com.aether.core.db.DatabasePool(com.aether.core.db.DatabaseConfig.sqlite(dir.resolve("rows.db"), "sky"), io)) {
            var schema = new com.aether.sky.app.storage.SkySchema(db);
            schema.migrate();
            db.writeTransactionVoid(s -> {
                for (int i = 0; i < ChargeIntent.PAGE + 4; i++) {
                    String stage = switch (i) {
                        case 0 -> "OPEN";
                        case 1 -> "EXTERNAL";
                        case 2 -> "UNCONFIRMED";
                        default -> "REFUND";
                    };
                    String tx = "refund/" + new UUID(0, i);
                    s.update("INSERT INTO " + schema.pendingRefunds + "(tx_id,refund_id,actor_uuid,currency_code,"
                                    + "attempts,created_at,stage,reason) VALUES(?,?,?,'coins',0,0,?,'test')",
                            p -> p.setString(1, tx).setString(2, UUID.randomUUID().toString())
                                    .setString(3, UUID.randomUUID().toString()).setString(4, stage));
                }
                var first = ChargeIntent.pending(s, schema, "");
                assertEquals(ChargeIntent.PAGE, first.size());
                assertEquals(new UUID(0, 2), first.getFirst().chargeId());
                var tail = ChargeIntent.pending(s, schema, first.getLast().key());
                assertEquals(2, tail.size());
                assertEquals(new UUID(0, ChargeIntent.PAGE + 3), tail.getLast().chargeId());
            });
        }
    }
}
