package com.aether.economy.app;

import com.aether.core.arch.BytecodeArchGuard;
import com.aether.core.config.ConfigDiagnostics;
import com.aether.core.config.YamlLoader;
import com.aether.core.db.DatabaseConfig;
import com.aether.core.db.DatabasePool;
import com.aether.core.db.SqlDialect;
import com.aether.core.exec.BackgroundIoExecutor;
import com.aether.gameplay.economy.AccountId;
import com.aether.gameplay.economy.CurrencyId;
import com.aether.gameplay.economy.CurrencySpec;
import com.aether.gameplay.economy.EconomyError;
import com.aether.gameplay.economy.EconomyReportService;
import com.aether.gameplay.economy.EconomyLedgerService;
import com.aether.gameplay.economy.LedgerRoutingPolicy;
import com.aether.gameplay.economy.LedgerTransfer;
import com.aether.gameplay.economy.MoneyMath128;
import com.aether.gameplay.economy.TransferResult;
import com.aether.gameplay.economy.TxChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class AetherEconomyTest {

    @Test
    void thinEconomyPluginHasZeroNmsNettySqlRawYamlOrRawJavaPluginBytecode() {
        BytecodeArchGuard guard = BytecodeArchGuard.scanMainClassesOf(AetherEconomyPlugin.class);
        assertTrue(guard.classCount() >= 6);
        guard.assertNoPackageCycles("com.aether.economy.app");
        guard.assertAllPackagesNullMarked();
        guard.assertNoMutableStaticFields();
        guard.assertNoPublicListener();
        guard.assertNoDirectSubclassOf("org.bukkit.plugin.java.JavaPlugin");
        guard.assertPublicApiNeverExposes(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "it.unimi.dsi.fastutil.",
                "com.github.benmanes.caffeine.",
                "net.milkbowl.vault.",
                "me.clip.placeholderapi.",
                "net.luckperms.api.",
                "de.bluecolored.bluemap.",
                "net.momirealms.craftengine.",
                "net.skinsrestorer."
        ));
        guard.assertNoDependencyOn(List.of(
                "net.minecraft.",
                "org.bukkit.craftbukkit.",
                "ca.spottedleaf.moonrise.",
                "ca.spottedleaf.concurrentutil.",
                "com.aether.engine.internal.",
                "com.aether.engine.ui.view.internal.",
                "io.netty.",
                "java.sql.",
                "javax.sql.",
                "com.zaxxer.hikari.",
                "org.yaml.snakeyaml.",
                "org.snakeyaml.",
                "com.github.retrooper.packetevents.",
                "io.github.retrooper.packetevents.",
                "net.momirealms.sparrow.",
                "net.milkbowl.vault.",
                "me.clip.placeholderapi.",
                "net.luckperms.api.",
                "de.bluecolored.bluemap.",
                "net.momirealms.craftengine.",
                "net.skinsrestorer."
        ));
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.Server", "getOfflinePlayer");
        guard.assertNoMethodCall("org.bukkit.Bukkit", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.Server", "getScheduler");
        guard.assertNoMethodCall("org.bukkit.World", "getNearbyEntities");
        guard.assertNoMethodCall("org.bukkit.inventory.ItemStack", "getItemMeta");
    }

    @Test
    void receiptsKeepCurrencyAndZeroAdjustmentsAcrossRestart(@TempDir Path dir) throws Exception {
        var config = EconomyConfig.codec(dir).decode(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")), new ConfigDiagnostics());
        var user = UUID.randomUUID();
        var wallet = AccountId.player(user);
        var zero = UUID.randomUUID();
        var coins = CurrencyId.COINS;
        var dust = CurrencyId.of("stardust");
        var tx = new LedgerTransfer(UUID.randomUUID(), TxChannel.ADMIN, "test", user, List.of(
                new LedgerTransfer.Leg(wallet, coins, 50, true, 100000),
                new LedgerTransfer.Leg(wallet, dust, 7, true, 100000),
                new LedgerTransfer.Leg(AccountId.system("project=x;y|z"), coins, -50, false, Long.MAX_VALUE)), "mixed");
        try (var io = new BackgroundIoExecutor("receipts", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("eco.db"), "eco"), io)) {
            pool.migrate(EconomyMigrations.ALL);
            for (boolean restart : List.of(false, true)) {
                try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> { throw new AssertionError(ex); })) {
                    var adjustment = ledger.setBalance(zero, "test", user, wallet, coins, 10000, "noop");
                    assertEquals(restart, assertInstanceOf(TransferResult.Committed.class, adjustment).idempotentReplay());
                    var receipt = assertInstanceOf(TransferResult.Committed.class, ledger.submit(tx).get(5, TimeUnit.SECONDS));
                    assertEquals(restart, receipt.idempotentReplay());
                    assertEquals(50L, receipt.deltas().get(new TransferResult.BalanceKey(wallet, coins)));
                    assertEquals(7L, receipt.deltas().get(new TransferResult.BalanceKey(wallet, dust)));
                    assertEquals(10050L, ledger.balanceMinor(wallet, coins));
                    assertEquals(10050L, receipt.postBalances().get(new TransferResult.BalanceKey(wallet, coins)));
                    if (!restart) {
                        ledger.recordPlayerName(user, "OldName");
                        ledger.flushPending();
                        assertEquals(user, ledger.findPlayerByName("oldname"));
                        ledger.recordPlayerName(user, "NewName");
                    }
                    assertNull(ledger.findPlayerByName("OldName"));
                    assertEquals(user, ledger.findPlayerByName("newname"));
                }
            }
        }
    }

    @Test
    void sqliteWalLedgerSupportsTaxedTransfersIdempotencyReloadRecoveryAndReports(@TempDir Path tempDir) throws Exception {
        ConfigDiagnostics cfgDiag = new ConfigDiagnostics();
        EconomyConfig config = EconomyConfig.codec(tempDir).decode(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")
        ), cfgDiag);
        assertEquals(0, cfgDiag.errorCount(), cfgDiag::formatReport);
        assertEquals(0, cfgDiag.warningCount(), cfgDiag::formatReport);
        assertEquals(SqlDialect.SQLITE, config.database().dialect());
        CurrencySpec coins = config.currencies().require(CurrencyId.COINS);
        Path dbFile = tempDir.resolve("economy.db");

        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();
        AccountId aliceAcc = AccountId.player(alice);
        AccountId bobAcc = AccountId.player(bob);
        UUID payTxId = UUID.randomUUID();
        LedgerTransfer payTx = LedgerTransfer.pay(payTxId, "Test", alice, bob, coins, 5_000L, 50L, "trade");

        assertEquals("aether:coins", CurrencyId.COINS.key().asString());

        try (BackgroundIoExecutor io = new BackgroundIoExecutor("eco-test-io", 8);
             DatabasePool pool = new DatabasePool(DatabaseConfig.sqlite(dbFile, "eco-test"), io)) {
            pool.migrate(EconomyMigrations.ALL);
            try (MemoryBackedLedger ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> {
                throw new AssertionError(ex);
            })) {
                ledger.onPlayerJoin(alice, "Alice");
                ledger.onPlayerJoin(bob, "Bob");
                assertEquals(alice, ledger.findPlayerByName("alice"));

                // Default starting balance = 100.00 (10_000 minor)
                assertEquals(10_000L, ledger.balanceMinor(aliceAcc, CurrencyId.COINS));

                // Taxed P2P transfer: Alice sends 50.00 (5000 minor) with 1% tax (50 minor)
                long tax = MoneyMath128.multiplyPpm(5_000L, coins.rules().payTaxPpm(), MoneyMath128.Rounding.HALF_UP);
                assertEquals(50L, tax);

                TransferResult.Committed first = assertInstanceOf(TransferResult.Committed.class, ledger.executeAtomic(payTx));
                assertFalse(first.idempotentReplay());
                assertEquals(5_000L, ledger.balanceMinor(aliceAcc, CurrencyId.COINS));
                assertEquals(14_950L, ledger.balanceMinor(bobAcc, CurrencyId.COINS));

                // In-memory idempotent replay does not double-charge
                TransferResult.Committed replay = assertInstanceOf(TransferResult.Committed.class, ledger.executeAtomic(payTx));
                assertTrue(replay.idempotentReplay());
                assertEquals(5_000L, ledger.balanceMinor(aliceAcc, CurrencyId.COINS));

                // Overdraft rejected atomically without mutating state
                LedgerTransfer overdraft = LedgerTransfer.burn(UUID.randomUUID(), TxChannel.SHOP, "Shop", alice, aliceAcc, coins, 999_999L, "fail");
                TransferResult.Rejected rej = assertInstanceOf(TransferResult.Rejected.class, ledger.executeAtomic(overdraft));
                assertEquals(EconomyError.INSUFFICIENT_FUNDS, rej.error());
                assertEquals(5_000L, ledger.balanceMinor(aliceAcc, CurrencyId.COINS));

                // Toggle pay blocked + flush pending writes before querying cached reports
                assertTrue(ledger.togglePayBlocked(bob, "Bob"));
                assertTrue(ledger.isPayBlocked(bob));
                ledger.onPlayerQuit(bob);
                ledger.flushPending();

                // Async leaderboard, history, and total supply
                List<EconomyReportService.BalanceRow> top = ledger.leaderboard(CurrencyId.COINS, 1, 10).get(5, TimeUnit.SECONDS);
                assertEquals(2, top.size());
                assertEquals(bob, top.get(0).playerId());
                assertEquals("Bob", top.get(0).playerName());
                assertEquals(14_950L, top.get(0).balanceMinor());

                List<EconomyReportService.LedgerRecord> history = ledger.playerHistory(alice, 1, 10).get(5, TimeUnit.SECONDS);
                assertEquals(1, history.size());
                assertEquals(-5_000L, history.get(0).deltaMinor());
                assertEquals(history, ledger.accountHistory(aliceAcc, 1, 10).get(5, TimeUnit.SECONDS));
                assertEquals(0L, ledger.balanceMinor(AccountId.island(alice), CurrencyId.COINS));
                assertTrue(ledger.accountHistory(AccountId.island(alice), 1, 10).get(5, TimeUnit.SECONDS).isEmpty());
                assertTrue(ledger.accountHistory(aliceAcc, Integer.MAX_VALUE, 50).get(5, TimeUnit.SECONDS).isEmpty());

                long supply = ledger.totalSupply(CurrencyId.COINS).get(5, TimeUnit.SECONDS);
                assertEquals(19_950L, supply);
            }
            // Daily island settlement IDs can be replayed after a long shutdown.
            pool.writeTransactionVoid(s -> s.execute("UPDATE aethereco_tx_idempotency SET ts_ms=1"));
        }

        // Cold restart verifies lazy LRU loading + durable cross-restart idempotency replay
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("eco-reload-io", 4);
             DatabasePool pool = new DatabasePool(DatabaseConfig.sqlite(dbFile, "eco-reload"), io);
             MemoryBackedLedger reloaded = new MemoryBackedLedger(config::currencies, pool, io, ex -> {
                 throw new AssertionError(ex);
             })) {
            assertEquals(5_000L, reloaded.balanceMinor(aliceAcc, CurrencyId.COINS));
            assertEquals(14_950L, reloaded.balanceMinor(bobAcc, CurrencyId.COINS));
            assertTrue(reloaded.isPayBlocked(bob));
            assertEquals(bob, reloaded.findPlayerByName("BOB"));

            // Cross-restart replay of payTxId must NOT double-charge Alice
            TransferResult.Committed durableReplay = assertInstanceOf(TransferResult.Committed.class, reloaded.executeAtomic(payTx));
            assertTrue(durableReplay.idempotentReplay());
            assertEquals(5_000L, reloaded.balanceMinor(aliceAcc, CurrencyId.COINS));
            assertEquals(14_950L, reloaded.balanceMinor(bobAcc, CurrencyId.COINS));
        }
    }

    @Test
    void invalidEconomyConfigReportsDiagnosticsAndRapidReconnectPreservesOnlineSession(@TempDir Path tempDir) throws Exception {
        ConfigDiagnostics badDiag = new ConfigDiagnostics();
        EconomyConfig bad = EconomyConfig.codec(tempDir).decode(YamlLoader.parseString("""
                currencies:
                  a: { display-name: A, symbol: "$", scale: 2, default-balance-minor: 500, max-balance-minor: 100 }
                  b: { display-name: B, symbol: "B", scale: 2, default-balance-minor: 10, max-balance-minor: 100, vault-primary: true }
                  c: { display-name: C, symbol: "C", scale: 2, default-balance-minor: 10, max-balance-minor: 100, vault-primary: true }
                """), badDiag);
        assertNull(bad);
        assertTrue(badDiag.errorCount() >= 2, badDiag::formatReport);

        EconomyConfig config = EconomyConfig.codec(tempDir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")
        ));
        Path dbFile = tempDir.resolve("reconnect.db");
        UUID player = UUID.randomUUID();
        AccountId account = AccountId.player(player);
        try (BackgroundIoExecutor io = new BackgroundIoExecutor("eco-reconn-io", 4);
             DatabasePool pool = new DatabasePool(DatabaseConfig.sqlite(dbFile, "eco-reconn"), io)) {
            pool.migrate(EconomyMigrations.ALL);
            try (MemoryBackedLedger ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> {
                throw new AssertionError(ex);
            })) {
                var queued = new java.util.ArrayDeque<Runnable>();
                ledger.attachIfAbsent(player, "Charlie", queued::add);
                ledger.attachIfAbsent(player, "Charlie", queued::add);
                assertEquals(1, queued.size());
                ledger.onPlayerQuit(player);
                queued.remove().run();
                assertFalse(ledger.isOnlineLoaded(player));
                org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> ledger.attachIfAbsent(player, "Charlie", task -> {
                    throw new IllegalStateException("closed");
                }));
                assertFalse(ledger.isOnlineLoaded(player));
                ledger.onPlayerJoin(player, "Charlie");
                assertTrue(ledger.isOnlineLoaded(player));
                CountDownLatch start = new CountDownLatch(1);
                var t1 = io.run(() -> {
                    awaitLatch(start);
                    for (int i = 0; i < 25; i++) ledger.onPlayerQuit(player);
                });
                var t2 = io.run(() -> {
                    awaitLatch(start);
                    for (int i = 0; i < 25; i++) ledger.onPlayerJoin(player, "Charlie");
                });
                start.countDown();
                t1.get(5, TimeUnit.SECONDS);
                t2.get(5, TimeUnit.SECONDS);
                // Final deterministic join after rapid reconnect storm restores clean online balance
                ledger.onPlayerJoin(player, "Charlie");
                assertTrue(ledger.isOnlineLoaded(player));
                assertEquals(10_000L, ledger.balanceMinor(account, CurrencyId.COINS));
                ledger.onPlayerQuit(player);
                assertFalse(ledger.isOnlineLoaded(player));
            }
        }
    }

    @Test
    void zeroNetIsRejectedBeforeConfirmationAndOnlySqliteIsAccepted(@TempDir Path dir) {
        assertEquals(0L, EconomyPlayerCommands.payableTax(1, 0).orElseThrow());
        assertEquals(0L, EconomyPlayerCommands.payableTax(1, 499_999).orElseThrow());
        assertTrue(EconomyPlayerCommands.payableTax(1, 500_000).isEmpty());
        assertEquals(1L, EconomyPlayerCommands.payableTax(2, 500_000).orElseThrow());
        assertTrue(EconomyPlayerCommands.payableTax(100, 1_000_000).isEmpty());
        for (String type : List.of("mariadb", "postgresql")) {
            var diag = new ConfigDiagnostics();
            var node = YamlLoader.parseString("database: {type: " + type + ", database: test}");
            assertNull(EconomyConfig.codec(dir).decode(node, diag));
            assertTrue(diag.formatReport().contains("requires SQLite"), diag::formatReport);
        }
    }

    @Test
    void liveLedgerKeepsTheSameDenominationAndBankEligibility(@TempDir Path dir) throws Exception {
        var codec = EconomyConfig.codec(dir);
        String yaml;
        try (var stream = AetherEconomyPlugin.class.getResourceAsStream("/config.yml")) {
            yaml = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        var live = codec.decodeOrThrow(YamlLoader.parseString(yaml));
        EconomyConfig.validateReload(live, codec.decodeOrThrow(YamlLoader.parseString(yaml)));
        for (String changed : List.of(yaml.replace("scale: 2", "scale: 3"),
                yaml.replace("island-bank-allowed: true", "island-bank-allowed: false"))) {
            var candidate = codec.decodeOrThrow(YamlLoader.parseString(changed));
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> EconomyConfig.validateReload(live, candidate));
        }
    }

    @Test
    void invalidExpenseReleasesReservationBeforeAnythingIsPosted(@TempDir Path dir) {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var coin = config.currencies().require(CurrencyId.COINS);
        var released = new java.util.concurrent.atomic.AtomicInteger();
        UUID actor = UUID.randomUUID(), tx = UUID.randomUUID();
        var account = AccountId.player(actor);
        var context = new LedgerRoutingPolicy.Context(tx, TxChannel.ISLAND_BANK, "test", "cost");
        var request = new LedgerRoutingPolicy.RoutingRequest(context, actor, actor, null, coin.id(), 100L);
        try (var io = new BackgroundIoExecutor("route", 1);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("amount.db"), "routes"), io)) {
            pool.migrate(EconomyMigrations.ALL);
            try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> { throw new AssertionError(ex); })) {
                var binding = ledger.registerRoutingPolicy(new LedgerRoutingPolicy() {
                    public Decision planIncome(RoutingRequest req, EconomyLedgerService service) { return Decision.Direct.INSTANCE; }
                    public Decision planExpense(RoutingRequest req, EconomyLedgerService service) {
                        var wrong = LedgerTransfer.burn(tx, context.channel(), "test", actor, account, coin, 101L, "cost");
                        return new Decision.Allow(wrong.legs(), null, released::incrementAndGet);
                    }
                });
                var rejected = assertInstanceOf(TransferResult.Rejected.class, ledger.routeExpense(request));
                assertEquals(EconomyError.ROUTING_REJECTED, rejected.error());
                assertEquals(1, released.get());
                assertEquals(10000L, ledger.balanceMinor(account, coin.id()));
                assertNull(ledger.durableReceipt(tx).join());
                binding.close();
                var paid = assertInstanceOf(TransferResult.Committed.class, ledger.routeExpense(request));
                ledger.confirm(paid).join();
                assertEquals(paid.deltas(), ledger.durableReceipt(tx).join().deltas());
            }
        }
    }

    @Test
    void failedRouteHookPreservesDebitsAndRetriesWithoutAnotherCharge(@TempDir Path dir) {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var coin = config.currencies().require(CurrencyId.COINS);
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        UUID actor = UUID.randomUUID(), tx = UUID.randomUUID();
        var account = AccountId.player(actor);
        var context = new LedgerRoutingPolicy.Context(tx, TxChannel.ISLAND_BANK, "test", "cost");
        var request = new LedgerRoutingPolicy.RoutingRequest(context, actor, actor, null, coin.id(), 100L);
        try (var io = new BackgroundIoExecutor("route", 1);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("routes.db"), "routes"), io)) {
            pool.migrate(EconomyMigrations.ALL);
            try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, ex -> { throw new AssertionError(ex); })) {
                ledger.registerRoutingPolicy(new LedgerRoutingPolicy() {
                    public Decision planIncome(RoutingRequest req, EconomyLedgerService service) {
                        throw new AssertionError("Expected an expense");
                    }

                    public Decision planExpense(RoutingRequest req, EconomyLedgerService service) {
                        var expense = LedgerTransfer.burn(tx, context.channel(), "test", actor, account, coin, 100L, "cost");
                        return new Decision.Allow(expense.legs(), () -> {
                            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("retry");
                        });
                    }
                });
                assertNull(ledger.durableReceipt(tx).join());
                var paid = assertInstanceOf(TransferResult.Committed.class, ledger.routeExpense(request));
                assertEquals(-100L, paid.deltas().get(new TransferResult.BalanceKey(account, coin.id())));
                ledger.flush().join();
                assertEquals(paid.deltas(), ledger.durableReceipt(tx).join().deltas());
                assertTrue(assertInstanceOf(TransferResult.Committed.class, ledger.routeExpense(request)).idempotentReplay());
                ledger.flush().join();
                assertEquals(2, attempts.get());
                assertEquals(9900L, ledger.balanceMinor(account, coin.id()));
            }
        }
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void ledgerReceiptRejectsAmbiguousRepeatAndRollsBackWithBatch(@TempDir Path dir) {
        try (var io = new com.aether.core.exec.BackgroundIoExecutor("ledger-retry", 2);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("retry.db"), "retry"), io)) {
            pool.migrate(EconomyMigrations.ALL);
            pool.writeTransactionVoid(s -> assertTrue(LedgerPersistence.claimFlush(s, "first")));
            pool.writeTransactionVoid(s -> assertFalse(LedgerPersistence.claimFlush(s, "first")));
            org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> pool.writeTransactionVoid(s -> {
                assertTrue(LedgerPersistence.claimFlush(s, "next"));
                throw new IllegalStateException("interrupted");
            }));
            pool.writeTransactionVoid(s -> assertTrue(LedgerPersistence.claimFlush(s, "next")));
        }
    }

    @Test
    void backlogAdmitsExactlyOneWholeTransferBeforeRejecting(@TempDir Path dir) throws Exception {
        var config = EconomyConfig.codec(dir).decodeOrThrow(YamlLoader.loadStream(
                AetherEconomyPlugin.class.getResourceAsStream("/config.yml")));
        var coins = config.currencies().require(CurrencyId.COINS);
        UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();
        var first = LedgerTransfer.pay(UUID.randomUUID(), "review", alice, bob, coins, 5000L, 0L, "accepted");
        var second = LedgerTransfer.pay(UUID.randomUUID(), "review", alice, bob, coins, 1000L, 0L, "busy");
        try (var io = new BackgroundIoExecutor("ledger-capacity", 1);
             var pool = new DatabasePool(DatabaseConfig.sqlite(dir.resolve("pressure.db"), "test"), io)) {
            pool.migrate(EconomyMigrations.ALL);
            try (var ledger = new MemoryBackedLedger(config::currencies, pool, io, e -> { throw new AssertionError(e); })) {
                var started = new java.util.concurrent.CompletableFuture<Void>();
                var release = new java.util.concurrent.CompletableFuture<Void>();
                io.execute(() -> {
                    started.complete(null);
                    release.join();
                });
                try {
                    started.get(5, TimeUnit.SECONDS);
                    for (int i = 0; i < 65535; i++) ledger.togglePayBlocked(alice, "Alice");
                    assertTrue(ledger.executeAtomic(first).isCommitted());
                assertTrue(assertInstanceOf(TransferResult.Committed.class, ledger.executeAtomic(first)).idempotentReplay());
                assertTrue(ledger.isPayBlocked(alice));
                org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.RejectedExecutionException.class,
                        () -> ledger.togglePayBlocked(alice, "Alice"));
                assertTrue(ledger.isPayBlocked(alice));
                    assertEquals(EconomyError.STORAGE_BUSY,
                            assertInstanceOf(TransferResult.Rejected.class, ledger.executeAtomic(second)).error());
                    assertEquals(5000, ledger.balanceMinor(AccountId.player(alice), CurrencyId.COINS));
                    assertEquals(15000, ledger.balanceMinor(AccountId.player(bob), CurrencyId.COINS));
                } finally {
                    release.complete(null);
                }
            }
            try (var recovered = new MemoryBackedLedger(config::currencies, pool, io, e -> { throw new AssertionError(e); })) {
                assertEquals(5000, recovered.balanceMinor(AccountId.player(alice), CurrencyId.COINS));
                assertEquals(15000, recovered.balanceMinor(AccountId.player(bob), CurrencyId.COINS));
                assertTrue(assertInstanceOf(TransferResult.Committed.class, recovered.executeAtomic(first)).idempotentReplay());
                assertEquals(1, recovered.playerHistory(alice, 1, 10).get(5, TimeUnit.SECONDS).size());
                assertTrue(recovered.executeAtomic(second).isCommitted());
            }
        }
    }
}
